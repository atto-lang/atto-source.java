package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.IsolatePolicy;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** A task that awaits its own socket operation takes the socket down with it when it is cancelled. */
final class SocketTaskCancellationTest {
    private static final int PORT = 16437;
    @TempDir Path directory;

    private CompletableFuture<String> serve(String source) throws Exception {
        Path file = directory.resolve("main.atto");
        Files.writeString(file, source);
        return CompletableFuture.supplyAsync(() -> {
            var out = new ByteArrayOutputStream();
            var err = new ByteArrayOutputStream();
            try {
                int status = dev.oreslang.runtime.LinkedProgramRunner.runWithExitStatus(file,
                        IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.NETWORK),
                        dev.oreslang.runtime.ExecutionProfile.serverJit(), out, err).exitStatus();
                return status + ":" + out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
            } catch (Exception failure) {
                throw new IllegalStateException(out + " " + err, failure);
            }
        });
    }

    private static Socket connect(CompletableFuture<String> server) throws Exception {
        for (int attempt = 0; attempt < 200; attempt++) {
            if (server.isDone()) fail("server ended early: " + server.get());
            try {
                return new Socket("127.0.0.1", PORT);
            } catch (java.net.ConnectException notYet) {
                Thread.sleep(50);
            }
        }
        return fail("server never listened");
    }

    /** The peer never reads, so the write stays pending until the task is cancelled. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void cancellingAStalledWriterClosesTheSocket() throws Exception {
        var server = serve("""
                susp fnc flood(take! NioWriter output, Channel<int> started): int {
                  writech started, 1;
                  while true do
                    let batch = Bytes.from_string("0123456789abcdef");
                    while batch.size() < 524288 do set batch <- batch.concat(batch); done
                    await output.write_owned_bytes_async(take! batch);
                  done
                  return 0;
                }
                pub susp fnc main(): int {
                  val listener = await network.listen_async("127.0.0.1", 16437);
                  val socket = await listener.accept_async();
                  val (input, output) = socket.split();
                  val Channel<int> started = Channel<int>.bounded(1);
                  val writing = task<int> { return await flood(take! output, started); };
                  val ready = readch started;
                  await process.sleep_async(500);
                  writing.cancel_task();
                  return 0;
                }
                """);
        try (Socket peer = connect(server)) {
            assertEquals("0:", server.get(40, TimeUnit.SECONDS));
            peer.setSoTimeout(10_000);
            InputStream input = peer.getInputStream();
            byte[] buffer = new byte[65536];
            try {
                while (input.read(buffer) >= 0) { }
            } catch (java.net.SocketTimeoutException open) {
                fail("the cancelled writer left its socket open");
            } catch (java.net.SocketException reset) {
                // A reset also proves the socket is gone.
            }
        }
    }

    /** Byte string sizes and elements are ordinary ints that `set` can store. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void byteStringNumbersAreOrdinaryInts() throws Exception {
        var run = serve("""
                pub fnc main(): int {
                  val data = Bytes.from_string("a.b");
                  val int size = data.size();
                  let int total = -1;
                  set total <- size;
                  set total <- total + data.byte_at(1);
                  set total <- data.byte_at(1);
                  if total != 46 || size != 3 do return 1; fi
                  return 0;
                }
                """);
        assertEquals("0:", run.get(40, TimeUnit.SECONDS));
    }

    @Test
    void aSynchronousCallableMayOnlyHandItsTaskStraightToTheCaller() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck("""
                fnc later(int x): Future<int> {
                  let Future<int> child = task { return x; };
                  return child;
                }
                pub fnc main(): int { return 0; }
                """));
        for (String gap : new String[] {"if x == 0 do throw! new Error(\"lost\"); fi return child;", "return x;"}) {
            String result = gap.endsWith("return x;") ? "int" : "Future<int>";
            var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                    fnc later(int x): %s {
                      let Future<int> child = task { return x; };
                      %s
                    }
                    pub fnc main(): int { return 0; }
                    """.formatted(result, gap)));
            assertTrue(failure.getMessage().contains("E_EFFECT"), failure::getMessage);
        }
    }
}
