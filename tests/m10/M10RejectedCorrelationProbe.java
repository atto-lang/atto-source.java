import java.io.DataInputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Real UDS exchange against the blocking host client; deliberately independent frame writer. */
public final class M10RejectedCorrelationProbe {
    private static final String ACTOR = "counter";
    private static final long[] ID = {11, 12, 13, 14};
    private static final byte[] KEY = new byte[32];
    private static final long REASON = 42;
    static { Arrays.fill(KEY, (byte) 7); }

    private static ByteBuffer frame(byte kind, long[] ids, long value) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(84);
        b.putInt(80).putInt(0x4154544f).putShort((short) 1).put(kind).put((byte) 0);
        for (long id : ids) b.putLong(id);
        b.putLong(value);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
        mac.update(ACTOR.getBytes(StandardCharsets.UTF_8));
        mac.update(b.array(), 4, 48);
        b.put(mac.doFinal()).flip();
        return b;
    }
    private static void read(SocketChannel channel, byte kind) throws IOException {
        byte[] bytes = new DataInputStream(Channels.newInputStream(channel)).readNBytes(84);
        if (bytes.length != 84 || bytes[10] != kind)
            throw new IOException("unexpected client request");
    }
    private static void write(SocketChannel channel, ByteBuffer frame) throws IOException {
        while (frame.hasRemaining()) channel.write(frame);
    }
    private static void run(boolean duringSend, int mismatch) throws Exception {
        Path dir = Files.createTempDirectory("m10-reject-");
        Path socket = dir.resolve("s");
        try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
             var executor = Executors.newSingleThreadExecutor()) {
            listener.bind(UnixDomainSocketAddress.of(socket));
            var peer = executor.submit(() -> {
                try (var channel = listener.accept()) {
                    read(channel, AttoM10ProxyIpcGateway.HELLO);
                    if (duringSend) {
                        write(channel, frame(AttoM10ProxyIpcGateway.HELLO_OK, ID, 1));
                        read(channel, AttoM10ProxyIpcGateway.SEND);
                    }
                    long[] ids = ID.clone();
                    if (mismatch >= 0) ids[mismatch]++;
                    write(channel, frame(AttoM10ProxyIpcGateway.REJECTED, ids, REASON));
                }
                return null;
            });
            try {
                AttoM10ProxyIpcGateway.send_request_blocking(socket, ACTOR,
                        ID[0], ID[1], ID[2], ID[3], 99, KEY);
                throw new AssertionError("rejection unexpectedly returned delivery");
            } catch (AttoM10ProxyIpcGateway.RemoteRejected verified) {
                if (mismatch >= 0 || verified.reason != REASON)
                    throw new AssertionError("uncorrelated refusal accepted", verified);
            } catch (IOException invalid) {
                if (mismatch < 0 || !invalid.getMessage().contains("wrong stage or forged/crossed correlation"))
                    throw new AssertionError("wrong failure classification", invalid);
            } finally {
                listener.close();
                peer.get(5, TimeUnit.SECONDS);
            }
        } finally {
            Files.deleteIfExists(socket);
            Files.deleteIfExists(dir);
        }
    }
    public static void main(String[] args) throws Exception {
        for (boolean duringSend : new boolean[]{false, true})
            for (int mismatch = -1; mismatch < 4; mismatch++) run(duringSend, mismatch);
        System.out.println("M10_REJECTED_CORRELATION matched=2 mismatched=8");
    }
}
