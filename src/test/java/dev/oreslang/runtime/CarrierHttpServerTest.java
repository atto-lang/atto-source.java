package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Real loopback sockets driven by the production VM control carrier and NIO keeper. */
@Timeout(15)
final class CarrierHttpServerTest {
    private static final String GET = "GET /first HTTP/1.1\r\nHost: localhost\r\n\r\n";

    private static OresVM vm() {
        OresVM vm = OresVM.createConfigured(Runnable::run, null, "1");
        vm.startup();
        return vm;
    }

    private static CarrierHttpServer server(OresVM vm, int limit, int millis,
                                             Consumer<CarrierHttpServer.Exchange> received) throws IOException {
        CarrierHttpServer server = new CarrierHttpServer(vm,
                new InetSocketAddress("127.0.0.1", 0), 4, limit, millis,
                raw -> received.accept((CarrierHttpServer.Exchange) raw));
        server.start();
        return server;
    }

    private static Socket connect(CarrierHttpServer server) throws IOException {
        Socket peer = new Socket();
        peer.connect(new InetSocketAddress("127.0.0.1", server.port()));
        peer.setSoTimeout(5000);
        return peer;
    }

    private static void send(Socket peer, String text) throws IOException {
        peer.getOutputStream().write(text.getBytes(StandardCharsets.ISO_8859_1));
        peer.getOutputStream().flush();
    }

    private static String all(Socket peer) throws IOException {
        return new String(peer.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
    }

    private static void reply(CarrierHttpServer.Exchange exchange, String body) {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.flush(true).whenCompleteRuntime((ignored, error) -> exchange.retire(error == null));
        } catch (IOException error) { throw new AssertionError(error); }
    }

    private static void waitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("latch did not open");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void outsideCarrierRejectCannotWriteWhileCarrierIsHeld() throws Exception {
        try (OresVM vm = vm()) {
            var accepted = new ArrayBlockingQueue<CarrierHttpServer.Exchange>(1);
            CarrierHttpServer server = server(vm, 1024, 5000, accepted::add);
            CountDownLatch occupied = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            try (Socket peer = connect(server)) {
                send(peer, GET);
                var exchange = accepted.poll(5, TimeUnit.SECONDS);
                assertNotNull(exchange);
                vm.executeTransport(() -> { occupied.countDown(); waitLatch(release); });
                assertTrue(occupied.await(5, TimeUnit.SECONDS));
                var denied = exchange.reject(500);
                assertFalse(denied.isDone());
                peer.setSoTimeout(100);
                assertThrows(SocketTimeoutException.class, () -> peer.getInputStream().read());
                peer.setSoTimeout(5000);
                release.countDown();
                denied.get(5, TimeUnit.SECONDS);
                assertEquals("HTTP/1.1 500 Internal Server Error\r\nConnection: close\r\nContent-length: 0\r\n\r\n"
                                .toLowerCase(java.util.Locale.ROOT),
                        normalizedEmptyResponse(all(peer), 500));
            } finally {
                release.countDown();
                server.stop(0).get(5, TimeUnit.SECONDS);
            }
        }
    }

    private static String normalizedEmptyResponse(String wire, int status) {
        assertTrue(wire.startsWith("HTTP/1.1 " + status + " "), wire);
        int end = wire.indexOf("\r\n\r\n");
        assertEquals(wire.length() - 4, end, "one complete bodyless response");
        String[] lines = wire.substring(0, end).split("\r\n");
        java.util.Arrays.sort(lines, 1, lines.length, String.CASE_INSENSITIVE_ORDER);
        return (String.join("\r\n", lines) + "\r\n\r\n").toLowerCase(java.util.Locale.ROOT);
    }

    @Test
    void drainWaitsForAdmissionTimerPublicationOrCancellation() throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            try (OresVM vm = vm()) {
                var timer = new OresFuture<Void>();
                var registered = new CountDownLatch(1);
                var expired = new AtomicInteger();
                CarrierHttpServer server = server(vm, 1024, 5000, exchange -> {
                    exchange.watchAdmission(timer, expired::incrementAndGet);
                    registered.countDown();
                });
                try (Socket peer = connect(server)) {
                    send(peer, GET);
                    assertTrue(registered.await(5, TimeUnit.SECONDS));
                    var drained = server.stop(0);
                    assertEquals(-1, peer.getInputStream().read());
                    assertFalse(drained.isDone());
                    if (cancel) timer.cancel(false);
                    else timer.completeFromRuntime(null);
                    drained.get(5, TimeUnit.SECONDS);
                    assertEquals(cancel ? 0 : 1, expired.get());
                } finally {
                    timer.cancel(false);
                    server.stop(0).get(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test
    void stopDoesNotPublishDrainBeforeTheAcceptedCarrierTurnLeaves() throws Exception {
        try (OresVM vm = vm()) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger receives = new AtomicInteger();
            CarrierHttpServer server = server(vm, 1024, 5000, exchange -> {
                receives.incrementAndGet();
                entered.countDown();
                waitLatch(release);
            });
            try (Socket peer = connect(server)) {
                send(peer, GET);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var drained = server.stop(0);
                assertFalse(drained.isDone(), "socket closure is not a physical callback receipt");
                release.countDown();
                drained.get(5, TimeUnit.SECONDS);
                assertEquals(1, receives.get());
                assertEquals(-1, peer.getInputStream().read());
            } finally {
                release.countDown();
                server.stop(0).get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void deadlineRejectsPartialHeaderAndBodyWithoutGuestAdmission() throws Exception {
        try (OresVM vm = vm()) {
            AtomicInteger receives = new AtomicInteger();
            CarrierHttpServer server = server(vm, 1024, 250, exchange -> {
                receives.incrementAndGet();
                reply(exchange, "ok");
            });
            try {
                for (String partial : new String[] {"GET /first HTTP/1.1\r\nHost: local",
                        "POST /first HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n\r\nab"}) {
                    try (Socket peer = connect(server)) {
                        send(peer, partial);
                        String wire = all(peer);
                        assertTrue(wire.startsWith("HTTP/1.1 408 Request Timeout\r\n"), wire);
                        assertTrue(wire.endsWith("\r\n\r\n"), wire);
                    }
                }
                assertEquals(0, receives.get());
                try (Socket peer = connect(server)) {
                    send(peer, GET.replace("\r\n\r\n", "\r\nConnection: close\r\n\r\n"));
                    assertTrue(all(peer).endsWith("\r\n\r\nok"));
                }
                assertEquals(1, receives.get());
            } finally { server.stop(0).get(5, TimeUnit.SECONDS); }
        }
    }

    @Test
    void surplusFrameClosesAfterFirstResponseWithoutDispatchingSentinel() throws Exception {
        try (OresVM vm = vm()) {
            AtomicInteger receives = new AtomicInteger();
            CarrierHttpServer server = server(vm, 1024, 5000, exchange -> {
                receives.incrementAndGet();
                reply(exchange, exchange.getRequestURI().toString());
            });
            try {
                try (Socket peer = connect(server)) {
                    send(peer, GET + GET.replace("/first", "/sentinel"));
                    String wire = all(peer);
                    assertTrue(wire.startsWith("HTTP/1.1 200 OK\r\n"));
                    assertTrue(wire.endsWith("\r\n\r\n/first"), wire);
                    assertFalse(wire.contains("/sentinel"));
                }
                assertEquals(1, receives.get());
                try (Socket peer = connect(server)) {
                    send(peer, GET.replace("\r\n\r\n", "\r\nConnection: close\r\n\r\n"));
                    assertTrue(all(peer).endsWith("\r\n\r\n/first"));
                }
                assertEquals(2, receives.get());
            } finally { server.stop(0).get(5, TimeUnit.SECONDS); }
        }
    }

    @Test
    void errorCanReplaceUnsubmittedHeadersButNeverAnAlreadyWrittenPrefix() throws Exception {
        try (OresVM vm = vm()) {
            var accepted = new ArrayBlockingQueue<CarrierHttpServer.Exchange>(1);
            CarrierHttpServer server = server(vm, 1024, 5000, accepted::add);
            try {
                try (Socket peer = connect(server)) {
                    send(peer, GET);
                    var exchange = accepted.poll(5, TimeUnit.SECONDS);
                    assertNotNull(exchange);
                    exchange.sendResponseHeaders(200, 2);
                    // The staged body is incomplete. Rejection owns the first
                    // wire status and must discard that earlier memory buffer.
                    exchange.reject(500).get(5, TimeUnit.SECONDS);
                    String wire = all(peer);
                    assertTrue(wire.startsWith("HTTP/1.1 500 Internal Server Error\r\n"), wire);
                    assertFalse(wire.contains("HTTP/1.1 200"));
                    assertTrue(wire.endsWith("\r\n\r\n"));
                }
                try (Socket peer = connect(server)) {
                    send(peer, GET);
                    var exchange = accepted.poll(5, TimeUnit.SECONDS);
                    assertNotNull(exchange);
                    exchange.sendResponseHeaders(200, 0);
                    exchange.flush(false).get(5, TimeUnit.SECONDS);
                    assertThrows(ExecutionException.class, () -> exchange.reject(500).get(5, TimeUnit.SECONDS));
                    String wire = all(peer);
                    assertTrue(wire.startsWith("HTTP/1.1 200 OK\r\n"), wire);
                    assertFalse(wire.contains("HTTP/1.1 500"));
                }
            } finally { server.stop(0).get(5, TimeUnit.SECONDS); }
        }
    }

    @Test
    void blockedResponseWriteFailsAtDeadlineWithoutBlockingOtherRequests() throws Exception {
        try (OresVM vm = vm()) {
            int bodySize = 16 * 1024 * 1024;
            var flushed = new AtomicReference<OresFuture<Void>>();
            CountDownLatch started = new CountDownLatch(1);
            CarrierHttpServer server = server(vm, bodySize, 1000, exchange -> {
                if (exchange.getRequestURI().getPath().equals("/fast")) {
                    reply(exchange, "ok");
                    return;
                }
                try {
                    exchange.sendResponseHeaders(200, bodySize);
                    exchange.getResponseBody().write(new byte[bodySize]);
                    flushed.set(exchange.flush(true));
                    started.countDown();
                } catch (IOException invalid) { throw new AssertionError(invalid); }
            });
            try (Socket slow = new Socket()) {
                slow.setReceiveBufferSize(1024);
                slow.connect(new InetSocketAddress("127.0.0.1", server.port()));
                send(slow, GET);
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertFalse(flushed.get().isDone());
                try (Socket other = connect(server)) {
                    send(other, GET.replace("/first", "/fast").replace("\r\n\r\n", "\r\nConnection: close\r\n\r\n"));
                    assertTrue(all(other).endsWith("\r\n\r\nok"));
                }
                assertThrows(ExecutionException.class, () -> flushed.get().get(5, TimeUnit.SECONDS));
            } finally { server.stop(0).get(5, TimeUnit.SECONDS); }
        }
    }

    @Test
    void compiledRootBoundaryReceivesTypedFiniteHeaderErrorsOverRealSockets() throws Exception {
        var port = new java.util.concurrent.CompletableFuture<Integer>();
        var guest = new java.util.concurrent.FutureTask<>(() -> CompiledHttpGuest.run(
                new String[]{"--allow-net-listen=127.0.0.1:0"}, java.util.List.of(), host ->
                        new OresScheduler.Task<Integer>() {
                            NativeHttp.Server server;
                            NativeHttp.Exchange request;
                            int pc;

                            @Override public OresScheduler.Step<Integer> resume(OresScheduler.Resume resume) {
                                if (resume.failure() != null) throw new java.util.concurrent.CompletionException(resume.failure());
                                switch (pc++) {
                                    case 0 -> {
                                        server = host.listen("127.0.0.1", 0, 4, 1024, 5000);
                                        port.complete(server.port());
                                        return OresScheduler.await(server.accept());
                                    }
                                    case 1 -> {
                                        request = (NativeHttp.Exchange) resume.value();
                                        assertEquals("invalid HTTP header", assertThrows(GuestOrdinaryThrow.class,
                                                () -> request.setHeader("Bad Header", "x")).error().message());
                                        assertEquals("transport-owned response header", assertThrows(GuestOrdinaryThrow.class,
                                                () -> request.setHeader("Content-Length", "x")).error().message());
                                        assertEquals("response headers exceed configured bounds", assertThrows(GuestOrdinaryThrow.class,
                                                () -> request.setHeader("X-Large", "x".repeat(32768))).error().message());
                                        return OresScheduler.await(request.respond(500, "text/plain", "checked"));
                                    }
                                    case 2 -> {
                                        assertThrows(IllegalStateException.class, () -> request.setHeader("X-Late", "x"));
                                        return OresScheduler.await(server.accept());
                                    }
                                    case 3 -> {
                                        var healthy = (NativeHttp.Exchange) resume.value();
                                        healthy.setHeader("X-Checked", "yes");
                                        return OresScheduler.await(healthy.respond(200, "text/plain", "ok"));
                                    }
                                    case 4 -> { return OresScheduler.await(server.shutdown(0)); }
                                    default -> { return OresScheduler.done(0); }
                                }
                            }
                        }));
        Thread thread = Thread.ofVirtual().start(guest);
        try {
            int address = port.get(5, TimeUnit.SECONDS);
            for (String status : new String[]{"500 Internal Server Error", "200 OK"}) {
                try (Socket peer = new Socket("127.0.0.1", address)) {
                    peer.setSoTimeout(5000);
                    send(peer, GET.replace("\r\n\r\n", "\r\nConnection: close\r\n\r\n"));
                    String wire = all(peer);
                    assertTrue(wire.startsWith("HTTP/1.1 " + status + "\r\n"), wire);
                    assertTrue(wire.endsWith(status.startsWith("500") ? "checked" : "ok"), wire);
                }
            }
            assertEquals(0, guest.get(5, TimeUnit.SECONDS));
        } finally {
            if (!guest.isDone()) guest.cancel(true);
            thread.join(5000);
        }
    }

    @Test
    void hostProducerFlushesAVisiblePrefixBeforeWaitingForTheNextChunk() throws Exception {
        try (OresVM vm = vm()) {
            var accepted = new ArrayBlockingQueue<CarrierHttpServer.Exchange>(1);
            CarrierHttpServer server = server(vm, 128, 5000, accepted::add);
            CountDownLatch next = new CountDownLatch(1);
            AtomicReference<Throwable> failed = new AtomicReference<>();
            Thread producer = null;
            try (Socket peer = connect(server)) {
                send(peer, GET.replace("\r\n\r\n", "\r\nConnection: close\r\n\r\n"));
                var exchange = accepted.poll(5, TimeUnit.SECONDS);
                assertNotNull(exchange);
                producer = Thread.ofVirtual().start(() -> {
                    try {
                        exchange.enableProgressiveHostStream();
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody().write("one".getBytes(StandardCharsets.ISO_8859_1));
                        waitLatch(next);
                        exchange.getResponseBody().write("two".getBytes(StandardCharsets.ISO_8859_1));
                        exchange.flush(true).get(5, TimeUnit.SECONDS);
                        exchange.retire(true);
                    } catch (Throwable failure) { failed.set(failure); }
                });
                String marker = "3\r\none\r\n";
                StringBuilder prefix = new StringBuilder();
                while (!prefix.toString().endsWith(marker)) {
                    int value = peer.getInputStream().read();
                    assertNotEquals(-1, value);
                    prefix.append((char) value);
                    assertTrue(prefix.length() < 4096);
                }
                assertTrue(prefix.toString().startsWith("HTTP/1.1 200 OK\r\n"));
                next.countDown();
                assertEquals("3\r\ntwo\r\n0\r\n\r\n", all(peer));
                producer.join(5000);
                assertFalse(producer.isAlive());
                assertNull(failed.get());
            } finally {
                next.countDown();
                server.stop(0).get(5, TimeUnit.SECONDS);
                if (producer != null) producer.join(5000);
            }
        }
    }
}
