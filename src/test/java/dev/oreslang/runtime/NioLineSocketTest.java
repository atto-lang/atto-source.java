package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousServerSocketChannel;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
final class NioLineSocketTest {
    private static final String HOST = "127.0.0.1";

    private static Context open(int port) {
        return open(RuntimePermissions.denyAll()
                .withAllowed(RuntimePermissions.Permission.NET, HOST + ":" + port)
                .withAllowed(RuntimePermissions.Permission.NET, "localhost:" + port)
                .withAllowed(RuntimePermissions.Permission.NET, "unused.invalid:" + port));
    }

    private static Context open(RuntimePermissions permissions) {
        var policy = IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.NETWORK);
        var context = policy.restrictedContextBuilder(ExecutionProfile.serverJit(), Set.of(),
                permissions, PermissionCheckMode.RUNTIME).build();
        context.initialize(OresLanguage.ID);
        return context;
    }

    private static OresContext runtime(Context context) {
        context.enter();
        try { return OresContext.get(null); }
        finally { context.leave(); }
    }

    private static void send(AsynchronousSocketChannel peer, byte[] bytes) throws Exception {
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) peer.write(buffer).get(5, TimeUnit.SECONDS);
    }

    private static String line(NioLineSocket socket) throws Exception {
        return socket.readLine(s -> s).get(5, TimeUnit.SECONDS);
    }

    @Test void splitCrLfUtf8ReadAheadAndFinalUnterminatedLine() throws Exception {
        try (var server = AsynchronousServerSocketChannel.open().bind(new InetSocketAddress(HOST, 0))) {
            int port = ((InetSocketAddress) server.getLocalAddress()).getPort();
            try (var context = open(port)) {
                var runtime = runtime(context);
                var accepted = server.accept();
                var socket = NativeIo.connect(runtime, HOST, port).get(5, TimeUnit.SECONDS);
                try (var peer = accepted.get(5, TimeUnit.SECONDS)) {
                    var first = socket.readLine(s -> s);
                    assertThrows(ExecutionException.class, () -> line(socket));
                    send(peer, "hello\r".getBytes(StandardCharsets.UTF_8));
                    assertEquals("hello", first.get(5, TimeUnit.SECONDS));
                    // A CR must settle before LF arrives. Cross the 8192 byte
                    // buffer boundary inside a multi-byte code point.
                    var text = "a".repeat(8190) + "€";
                    send(peer, ("\n" + text + "\n\r\nlast").getBytes(StandardCharsets.UTF_8));
                    peer.shutdownOutput();
                    assertEquals(text, line(socket));
                    assertEquals("", line(socket));
                    assertEquals("last", line(socket));
                    assertNull(line(socket));
                    assertNull(line(socket));
                    assertThrows(ExecutionException.class, () ->
                            socket.writeText("€".repeat(350_000)).get(5, TimeUnit.SECONDS));
                    socket.writeText("ok").get(5, TimeUnit.SECONDS);
                    var reply = ByteBuffer.allocate(2);
                    while (reply.hasRemaining()) assertTrue(peer.read(reply).get(5, TimeUnit.SECONDS) > 0);
                    assertEquals("ok", new String(reply.array(), StandardCharsets.UTF_8));
                    socket.closeAsync().get(5, TimeUnit.SECONDS);
                    socket.closeAsync().get(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test void cancellationAndContextRetirementRevokePendingReads() throws Exception {
        try (var server = AsynchronousServerSocketChannel.open().bind(new InetSocketAddress(HOST, 0))) {
            int port = ((InetSocketAddress) server.getLocalAddress()).getPort();
            for (boolean cancel : new boolean[] {true, false}) {
                try (var context = open(port)) {
                    var runtime = runtime(context);
                    var accepted = server.accept();
                    var socket = NativeIo.connect(runtime, HOST, port).get(5, TimeUnit.SECONDS);
                    try (var peer = accepted.get(5, TimeUnit.SECONDS)) {
                        var pending = socket.readLine(s -> s);
                        assertFalse(pending.isDone());
                        if (cancel) {
                            assertTrue(pending.cancel(false));
                            assertTrue(pending.isCancelled());
                        } else {
                            runtime.nativeIo().requestShutdown();
                            assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
                        }
                        assertEquals(-1, peer.read(ByteBuffer.allocate(1)).get(5, TimeUnit.SECONDS));
                        assertThrows(ExecutionException.class, () -> line(socket));
                    }
                }
            }
        }
    }

    @Test void aNameConnectsThroughTheCompletionGroup() throws Exception {
        try (var server = AsynchronousServerSocketChannel.open().bind(new InetSocketAddress(HOST, 0))) {
            int port = ((InetSocketAddress) server.getLocalAddress()).getPort();
            try (var context = open(port)) {
                var runtime = runtime(context);
                var accepted = server.accept();
                var socket = NativeIo.connect(runtime, "localhost", port).get(5, TimeUnit.SECONDS);
                try (var peer = accepted.get(5, TimeUnit.SECONDS)) {
                    send(peer, "hello\n".getBytes(StandardCharsets.UTF_8));
                    assertEquals("hello", line(socket));
                    socket.closeAsync().get(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test void aNameAloneDoesNotAuthorizeItsAddress() throws Exception {
        try (var server = AsynchronousServerSocketChannel.open().bind(new InetSocketAddress(HOST, 0))) {
            int port = ((InetSocketAddress) server.getLocalAddress()).getPort();
            var permissions = RuntimePermissions.denyAll()
                    .withAllowed(RuntimePermissions.Permission.NET, "localhost:" + port);
            try (var context = open(permissions)) {
                var runtime = runtime(context);
                var accepted = server.accept();
                var refused = assertThrows(ExecutionException.class,
                        () -> NativeIo.connect(runtime, "localhost", port).get(5, TimeUnit.SECONDS));
                assertInstanceOf(SecurityException.class, refused.getCause());
                assertFalse(accepted.isDone());
            }
        }
    }

    @Test void aFailedLookupReleasesItsSocket() throws Exception {
        try (var context = open(4567)) {
            var runtime = runtime(context);
            assertThrows(ExecutionException.class,
                    () -> NativeIo.connect(runtime, "unused.invalid", 4567).get(18, TimeUnit.SECONDS));
            assertThrows(SecurityException.class, () -> NativeIo.connect(runtime, HOST, 4568));
            assertThrows(SecurityException.class, () -> NativeIo.connect(runtime, "localhost", 4568));
        } // Closing the context fails if a loan or channel is still held.
    }

    @Test void lateTcpReceiptCannotFreeANewerOperationsSlot() throws Exception {
        try (var io = new AsyncNativeIo(1);
             var channel = AsynchronousSocketChannel.open()) {
            io.register(channel);
            var first = io.borrowTcp(channel);
            assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> io.borrowTcp(channel));
            first.run();
            var next = io.borrowTcp(channel);
            try {
                assertThrows(IllegalStateException.class, first::run);
                assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> io.borrowTcp(channel));
            } finally {
                next.run();
            }
            io.unregister(channel);
        }
    }
}
