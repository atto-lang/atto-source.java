package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Seeded stress proof of the NIO reactor boundary with a real Atto guest.
 *
 * <p>A task-per-connection echo server serves many concurrent clients that
 * write randomly sized chunks with random pauses, half-close, and read to EOF.
 * The test proves:</p>
 * <ul>
 *   <li>every byte is echoed exactly once, in order, per connection;</li>
 *   <li>ROOT carriers perform polling without a guest frame on the same stack;</li>
 *   <li>the VM starts no dedicated reactor and retires its carriers on close.</li>
 * </ul>
 */
final class AttoNioReactorStressGuestTest {

    private static final String SERVER = """
            pub async fnc echo_session(NioConnection socket): void {
              loop {
                val bytes = await socket.read_bytes_async(512);
                if bytes.size == 0 then
                  await socket.close_async();
                  return;
                fi
                await socket.write_bytes_async(bytes);
              }
            }

            pub async routine main(): void {
              val listener = await network.listen_async("127.0.0.1", %d);
              task scope {
                let int accepted = 0;
                loop {
                  if accepted == %d then break; fi
                  val socket = await listener.accept_async();
                  let Future<void> session = task {
                    await echo_session(socket);
                    return;
                  };
                  accepted = accepted + 1;
                }
              }
              await listener.close_async();
              return;
            }
            """;

    private static boolean isDedicatedNioThread(Thread thread) {
        String name = thread.getName();
        return name.startsWith("ores-nio-reactor-") || name.startsWith("ores-nio-completion-");
    }

    /** A frame that belongs to guest execution rather than host NIO plumbing. */
    private static boolean isGuestFrame(StackTraceElement frame) {
        String type = frame.getClassName();
        return type.startsWith("dev.oreslang.nodes.")
                || type.contains("OptimizedCallTarget")
                || type.startsWith("com.oracle.truffle.api.impl.DefaultCallTarget");
    }

    private static boolean isCarrier(Thread thread) {
        return thread.getName().startsWith("ores-root-process-") || isDedicatedNioThread(thread);
    }

    private static Set<Long> liveCarriers() {
        Set<Long> ids = ConcurrentHashMap.newKeySet();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && isCarrier(thread)) ids.add(thread.threadId());
        }
        return ids;
    }

    private static boolean isSelectorPoll(StackTraceElement frame) {
        return frame.getClassName().equals("dev.oreslang.runtime.NioReadinessGroup")
                && frame.getMethodName().equals("pollShared");
    }

    private static int freePort() throws Exception {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return probe.getLocalPort();
        }
    }

    private static Socket connect(int port) throws Exception {
        for (int attempt = 0; attempt < 400; attempt++) {
            try {
                return new Socket("127.0.0.1", port);
            } catch (ConnectException starting) {
                Thread.sleep(10);
            }
        }
        throw new AssertionError("guest listener never started on " + port);
    }

    /** One client: random chunks and pauses, half-close, read the echo to EOF. */
    private static byte[][] client(int port, long seed) throws Exception {
        Random random = new Random(seed);
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        Thread reader = null;
        try (Socket socket = connect(port)) {
            socket.setSoTimeout(20_000);
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            // A matching prefix is insufficient: successful EOF is part of the
            // half-close contract. Propagate read failures and timeouts.
            FutureTask<byte[]> response = new FutureTask<>(in::readAllBytes);
            reader = new Thread(response, "nio-stress-reader-" + seed);
            reader.start();
            int chunks = 1 + random.nextInt(8);
            for (int c = 0; c < chunks; c++) {
                byte[] chunk = new byte[1 + random.nextInt(random.nextInt(8) == 0 ? 4000 : 300)];
                random.nextBytes(chunk);
                out.write(chunk);
                out.flush();
                sent.write(chunk);
                if (random.nextInt(3) == 0) Thread.sleep(random.nextInt(4));
            }
            socket.shutdownOutput();
            return new byte[][] {sent.toByteArray(), response.get(20, TimeUnit.SECONDS)};
        } finally {
            // The socket has closed even if write, read or get failed; ensure
            // the helper cannot leak into subsequent stress seeds.
            if (reader != null) {
                reader.join(5_000);
                assertTrue(!reader.isAlive(), "echo reader did not terminate: " + reader.getName());
            }
        }
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {11, 2026, 777})
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void concurrentChunkedEchoKeepsGuestOffNioThreadsAndQuiescesOnClose(long seed) throws Exception {
        int port = freePort();
        int connections = 24;
        String source = SERVER.formatted(port, connections);
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        Set<Long> before = liveCarriers();

        List<String> violations = new CopyOnWriteArrayList<>();
        Set<String> sampledPollers = ConcurrentHashMap.newKeySet();
        Set<String> dedicatedNioThreads = ConcurrentHashMap.newKeySet();
        AtomicBoolean sampling = new AtomicBoolean(true);
        var pollingStarted = new CountDownLatch(1);
        Thread sampler = new Thread(() -> {
            while (sampling.get()) {
                for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
                    Thread thread = entry.getKey();
                    if (!isCarrier(thread) || before.contains(thread.threadId())) continue;
                    if (isDedicatedNioThread(thread)) dedicatedNioThreads.add(thread.getName());
                    StackTraceElement[] frames = entry.getValue();
                    if (Arrays.stream(frames).noneMatch(AttoNioReactorStressGuestTest::isSelectorPoll)) {
                        continue;
                    }
                    sampledPollers.add(thread.getName());
                    pollingStarted.countDown();
                    for (StackTraceElement frame : frames) {
                        if (isGuestFrame(frame)) {
                            violations.add(thread.getName() + " ran guest frame while polling: " + frame);
                            break;
                        }
                    }
                }
                Thread.onSpinWait();
            }
        }, "nio-stress-sampler");
        sampler.setDaemon(true);
        sampler.start();

        try (ExecutorService guest = Executors.newSingleThreadExecutor();
             ExecutorService clients = Executors.newFixedThreadPool(connections)) {
            Future<?> execution = guest.submit(() -> {
                try (Context context = Context.newBuilder(OresLanguage.ID)
                        .allowAllAccess(false)
                        .arguments(OresLanguage.ID, new String[] {"--ores-capabilities=NETWORK"})
                        .build()) {
                    context.eval(Source.newBuilder(OresLanguage.ID, source, "atto-nio-reactor-stress.atto")
                            .mimeType(OresLanguage.MIME_TYPE).build());
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                }
            });
            // Withhold every client until the guest's first listener accept
            // has put a ROOT carrier in the Selector.
            boolean observed = pollingStarted.await(8, TimeUnit.SECONDS);
            if (!observed) execution.cancel(true);
            assertTrue(observed, "the guest must park in its first accept");

            List<Future<byte[][]>> results = new ArrayList<>();
            for (int i = 0; i < connections; i++) {
                long clientSeed = seed * 1_000 + i;
                results.add(clients.submit(() -> client(port, clientSeed)));
            }
            for (int i = 0; i < connections; i++) {
                byte[][] exchange = results.get(i).get(60, TimeUnit.SECONDS);
                assertArrayEquals(exchange[0], exchange[1],
                        "seed " + seed + " client " + i + ": echo must be exact, in order, exactly once ("
                                + exchange[0].length + " sent, " + exchange[1].length + " echoed)");
            }
            execution.get(60, TimeUnit.SECONDS);
        } finally {
            sampling.set(false);
            sampler.join(5_000);
        }

        assertEquals(List.of(), violations, "polling must run outside guest turns");
        assertEquals(Set.of(), dedicatedNioThreads);
        assertTrue(!sampledPollers.isEmpty(), "the sampler must observe carrier-owned polling");
        assertTrue(sampledPollers.stream().allMatch(n -> n.startsWith("ores-root-process-")),
                "unexpected poller: " + sampledPollers);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Set<Long> leaked;
        do {
            leaked = liveCarriers();
            leaked.removeAll(before);
            if (leaked.isEmpty()) break;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        assertEquals(Set.of(), leaked, "closing the guest context retires every ROOT carrier it started");
    }
}
