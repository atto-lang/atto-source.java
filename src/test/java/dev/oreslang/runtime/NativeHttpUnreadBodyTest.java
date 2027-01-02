package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The listener without a VM closes a connection with an unread request body, and has to say so. */
final class NativeHttpUnreadBodyTest {
    interface Answer { void to(NativeHttp.Exchange exchange) throws Exception; }

    private static void respond(NativeHttp.Exchange exchange) throws Exception {
        exchange.respond(200, "text/plain", "ok").get(5, TimeUnit.SECONDS);
    }

    /** What the client reads in the Connection field, or null without one. */
    private static String connection(String request, Answer answer) throws Exception {
        try (var runtime = new ActorRuntime(); var http = new NativeHttp(runtime)) {
            var server = http.listen("127.0.0.1", 0, 4, 16, 10_000);
            try (var socket = new Socket("127.0.0.1", server.port())) {
                socket.setSoTimeout(5_000);
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                answer.to((NativeHttp.Exchange) server.accept().get(5, TimeUnit.SECONDS));
                var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String found = null;
                for (String line; (line = reader.readLine()) != null && !line.isEmpty(); )
                    if (line.regionMatches(true, 0, "connection:", 0, 11)) found = line.substring(11).trim();
                return found;
            }
        }
    }

    private static final String BODY = "POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 5\r\n\r\nhello",
            CHUNKED = "POST / HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n";

    @Test @Timeout(30)
    void anUnreadBodyAnnouncesTheClose() throws Exception {
        for (String request : new String[]{BODY, CHUNKED}) {
            assertEquals("close", connection(request, NativeHttpUnreadBodyTest::respond));
            assertEquals("close", connection(request, exchange -> {
                exchange.start(200, "text/plain").get(5, TimeUnit.SECONDS);
                exchange.finish().get(5, TimeUnit.SECONDS);
            }));
            assertEquals("close", connection(request, exchange -> {
                exchange.readChunk(2).get(5, TimeUnit.SECONDS);
                respond(exchange);
            }));
            assertEquals("close", connection(request, NativeHttp.Exchange::abort));
        }
    }

    @Test @Timeout(30)
    void aReadOrMissingBodyKeepsTheConnection() throws Exception {
        for (String request : new String[]{BODY, CHUNKED})
            assertEquals(null, connection(request, exchange -> {
                assertEquals("hello", exchange.bodyText().get(5, TimeUnit.SECONDS));
                respond(exchange);
            }));
        assertEquals(null, connection("GET / HTTP/1.1\r\nHost: a\r\n\r\n", NativeHttpUnreadBodyTest::respond));
        assertEquals(null, connection("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 0\r\n\r\n", NativeHttpUnreadBodyTest::respond));
    }
}
