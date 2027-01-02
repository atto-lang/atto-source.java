package atto.buffer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** One trusted Linux host invocation per process. No library is loaded in the JVM. */
public final class BufferHost {
    private static final int MAX_INPUT = 16 * 1024 * 1024;
    private static final int MAX_RESULT = 1024 * 1024;
    private static final int TIMEOUT_SECONDS = 15;
    private BufferHost() {}

    public static byte[] invoke(String module, String symbol, String digest, String[] grant)
            throws Exception {
        if (grant.length != 10 || !"regular".equals(grant[0]) ||
                !module.equals(grant[1]) || !symbol.equals(grant[2]) || !digest.equals(grant[3]))
            throw new IllegalArgumentException("E_NATIVE_DENIED");
        for (int i = 4; i <= 8; ++i)
            if (!Path.of(grant[i]).isAbsolute()) throw new IllegalArgumentException("E_NATIVE_PATH");
        if (!grant[9].matches("0|[1-9][0-9]{0,7}")) throw new IOException("E_NATIVE_LENGTH");
        int length = Integer.parseInt(grant[9]);
        if (length > MAX_INPUT) throw new IOException("E_NATIVE_LENGTH");
        byte[] payload = System.in.readNBytes(length + 1);
        if (payload.length != length) throw new IOException("E_NATIVE_LENGTH");
        var request = new ProcessBuilder(grant[4], grant[5], "--profile", "regular",
            "--allow-native", module, digest, "--host", grant[6], grant[7], "--native-lock",
            grant[8], "call-buffer", symbol, grant[9]);
        request.environment().clear();
        request.redirectError(ProcessBuilder.Redirect.DISCARD);
        return exchange(request, payload);
    }

    private static byte[] readFrame(InputStream input) throws IOException {
        try (input) {
            var header = input.readNBytes(4);
            if (header.length != 4) throw new IOException("E_NATIVE_SHORT_HEADER");
            int size = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (size < 0 || size > MAX_RESULT) throw new IOException("E_NATIVE_RESULT_LIMIT");
            var bytes = input.readNBytes(size + 1);
            if (bytes.length != size) throw new IOException("E_NATIVE_RESULT_LENGTH");
            return Arrays.copyOf(bytes, size);
        }
    }

    private static byte[] exchange(ProcessBuilder request, byte[] payload) throws Exception {
        Process child = request.start();
        try {
            // A blocked writer must not stop the deadline or the response reader.
            var send = new FutureTask<Void>(() -> {
                try (var stream = child.getOutputStream()) { stream.write(payload); }
                return null;
            });
            var receive = new FutureTask<byte[]>(() -> readFrame(child.getInputStream()));
            Thread.ofPlatform().daemon().start(send);
            Thread.ofPlatform().daemon().start(receive);
            if (!child.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                throw new IOException("E_NATIVE_TIMEOUT");
            if (child.exitValue() != 0) throw new IOException("E_NATIVE_EXIT");
            send.get(1, TimeUnit.SECONDS);
            return receive.get(1, TimeUnit.SECONDS);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                boolean interrupted = false;
                while (child.isAlive()) {
                    try { child.waitFor(); }
                    catch (InterruptedException e) { interrupted = true; }
                }
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    public static void publish(byte[] result) throws IOException {
        System.out.write(result);
        if (System.out.checkError()) throw new IOException("E_NATIVE_OUTPUT");
    }
}
