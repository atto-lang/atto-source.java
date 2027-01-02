package dev.oreslang.runtime;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sends one request after the other on one connection, for one thread. Never
 * sends a request again. Under load java.net.http.HttpClient reports about one
 * closed connection in 600,000 requests that a plain socket does not see.
 */
final class AttoLoadClient implements AutoCloseable {
    record Answer(int status, String version, String body) { }

    private static final Pattern LENGTH = Pattern.compile("(?i)\r\ncontent-length: (\\d+)"), VERSION = Pattern.compile("(?i)\r\nx-version: ([^\r]*)");
    private final Socket socket;
    private final byte[] buffer = new byte[8192];

    AttoLoadClient(int port) throws IOException {
        socket = new Socket("127.0.0.1", port);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(20_000);
    }

    Answer post(String path) throws IOException {
        socket.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: test\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        for (int used = 0; ; ) {
            int count = socket.getInputStream().read(buffer, used, buffer.length - used);
            if (count <= 0) throw new IOException("the answer ended after " + used + " bytes");
            used += count;
            String text = new String(buffer, 0, used, StandardCharsets.UTF_8);
            int head = text.indexOf("\r\n\r\n");
            if (head < 0) continue;
            Matcher length = LENGTH.matcher(text), version = VERSION.matcher(text);
            int bytes = length.find() ? Integer.parseInt(length.group(1)) : 0;
            if (used < head + 4 + bytes) continue;
            return new Answer(Integer.parseInt(text.substring(9, 12)), version.find() ? version.group(1) : "none",
                    text.substring(head + 4, head + 4 + bytes));
        }
    }

    /** One request on its own connection. */
    static Answer once(int port, String path) throws IOException {
        try (AttoLoadClient client = new AttoLoadClient(port)) { return client.post(path); }
    }

    @Override public void close() throws IOException { socket.close(); }
}
