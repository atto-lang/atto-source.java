package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class Http1InputTest {
    private static final String POST = "POST /echo HTTP/1.1\r\nHost: localhost\r\n";
    private static final String GET = "GET /shared HTTP/1.1\r\nHost: localhost\r\n\r\n";
    private static final String CHUNKED = POST + "Transfer-Encoding: chunked\r\n\r\n";

    private static byte[] wire(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static ByteBuffer input(String text) {
        return ByteBuffer.wrap(wire(text));
    }

    private static byte[] remaining(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    private static Http1Input.Request decode(String request, int limit) throws Exception {
        Http1Input decoder = new Http1Input(limit);
        ByteBuffer bytes = input(request);
        Http1Input.Request result = decoder.feed(bytes);
        assertNotNull(result);
        assertFalse(bytes.hasRemaining());
        assertFalse(decoder.empty());
        decoder.endOfInput();
        return result;
    }

    private static Http1Input.Failure reject(String request, int limit, int status) {
        Http1Input decoder = new Http1Input(limit);
        ByteBuffer bytes = input(request + GET);
        Http1Input.Failure failed = assertThrows(Http1Input.Failure.class, () -> decoder.feed(bytes));
        assertEquals(status, failed.status(), request.substring(0, Math.min(80, request.length())));
        assertFalse(decoder.takeContinue());
        // A rejected request can never become an accepted pipelined message.
        assertSame(failed, assertThrows(Http1Input.Failure.class, () -> decoder.feed(bytes)));
        return failed;
    }

    @Test
    void fixedBodyEverySplitPreservesRawUriDuplicateFieldsAndNextRequest() throws Exception {
        String first = "POST /items/a%2Fb/%E2%98%83?q=x%2By&q=z HTTP/1.1\r\n"
                + "Host: localhost:8080\r\n"
                + "X-Tag:  first \t\r\nx-tag: second\r\n"
                + "Content-Length: 5\r\n\r\n"
                + "a\u0000\u00ff\r\n";
        byte[] firstBytes = wire(first);
        byte[] next = wire(GET);
        byte[] whole = wire(first + GET);
        for (int split = 0; split <= firstBytes.length; split++) {
            Http1Input decoder = new Http1Input(32);
            assertTrue(decoder.empty());
            // Include a nonzero starting position, a read-only buffer, and
            // splits in the request line, CRLFs, values and binary body.
            ByteBuffer prefix = ByteBuffer.wrap(whole, 0, split).asReadOnlyBuffer();
            Http1Input.Request request = decoder.feed(prefix);
            assertFalse(prefix.hasRemaining(), "prefix split " + split);
            if (split < firstBytes.length) {
                assertNull(request, "prefix split " + split);
                ByteBuffer suffix = ByteBuffer.wrap(whole, split, whole.length - split);
                request = decoder.feed(suffix);
                assertEquals(firstBytes.length, suffix.position(), "suffix split " + split);
                assertArrayEquals(next, remaining(suffix));
            }
            assertNotNull(request);
            assertEquals("POST", request.method());
            assertEquals("/items/a%2Fb/%E2%98%83", request.uri().getRawPath());
            assertEquals("q=x%2By&q=z", request.uri().getRawQuery());
            assertEquals("/items/a%2Fb/%E2%98%83?q=x%2By&q=z", request.uri().toASCIIString());
            assertEquals("HTTP/1.1", request.protocol());
            assertEquals(List.of("first", "second"), request.headers().get("X-TAG"));
            assertArrayEquals(wire("a\u0000\u00ff\r\n"), request.body());
            assertTrue(request.keepAlive());
            decoder.endOfInput();
            assertThrows(IllegalStateException.class, () -> decoder.feed(input(GET)));
        }
    }

    @Test
    void chunkedBodyCanArriveBytewiseWithExtensionsAndTrailers() throws Exception {
        String request = CHUNKED
                + "3;name=token;quote=\"a;b\"\r\na\u0000b\r\n"
                + "2\r\n\u00ffx\r\n"
                + "0;done\r\nX-Checksum: value\r\n\r\n";
        Http1Input decoder = new Http1Input(5);
        byte[] bytes = wire(request);
        for (int i = 0; i < bytes.length - 1; i++) {
            ByteBuffer one = ByteBuffer.wrap(bytes, i, 1);
            assertNull(decoder.feed(one), "complete early at " + i);
            assertFalse(one.hasRemaining());
        }
        ByteBuffer finalAndNext = ByteBuffer.allocateDirect(1 + wire(GET).length);
        finalAndNext.put(bytes[bytes.length - 1]).put(wire(GET)).flip();
        Http1Input.Request result = decoder.feed(finalAndNext);
        assertNotNull(result);
        assertArrayEquals(wire("a\u0000b\u00ffx"), result.body());
        assertNull(result.headers().get("X-Checksum"), "trailers cannot overwrite admitted metadata");
        assertArrayEquals(wire(GET), remaining(finalAndNext));
    }

    @Test
    void emptyAndPartialEofAreDistinct() throws Exception {
        Http1Input empty = new Http1Input(8);
        assertNull(empty.feed(ByteBuffer.allocate(0)));
        assertTrue(empty.empty());
        empty.endOfInput();

        for (String partial : List.of(
                "GET /", "GET /shared HTTP/1.1\r", POST,
                POST + "Content-Length: 2\r\n\r\nx",
                CHUNKED + "3\r\nx", CHUNKED + "1\r\nx\r",
                CHUNKED + "0\r\nX-Trailer: value\r\n")) {
            Http1Input decoder = new Http1Input(16);
            assertNull(decoder.feed(input(partial)));
            assertFalse(decoder.empty());
            assertEquals(400, assertThrows(Http1Input.Failure.class, decoder::endOfInput).status());
        }
        assertTrue(decode(GET, 8).keepAlive());
    }

    @Test
    void preservesHttp10And11ConnectionSemantics() throws Exception {
        assertTrue(decode(GET, 16).keepAlive());
        assertFalse(decode(GET.replace("\r\n\r\n", "\r\nConnection: close\r\n\r\n"), 16)
                .keepAlive());
        Http1Input.Request old = decode("GET / HTTP/1.0\r\n\r\n", 16);
        assertEquals("HTTP/1.0", old.protocol());
        assertFalse(old.keepAlive());
        assertTrue(decode("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n", 16)
                .keepAlive());
        reject("GET / HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", 16, 400);
        reject(GET.replace("\r\n\r\n",
                "\r\nConnection: close\r\nConnection: keep-alive\r\n\r\n"), 16, 400);
        reject(GET.replace("\r\n\r\n", "\r\nConnection: Content-Length\r\n\r\n"), 16, 400);
        // A sender may list its own hop-by-hop fields, each once and none that frames the message.
        assertTrue(decode(GET.replace("\r\n\r\n",
                "\r\nConnection: keep-alive, X-Hop\r\nX-Hop: 1\r\n\r\n"), 16).keepAlive());
        for (String list : new String[]{"Transfer-Encoding", "Host", "X-Hop, x-hop", "X Hop"})
            reject(GET.replace("\r\n\r\n", "\r\nConnection: " + list + "\r\n\r\n"), 16, 400);
    }

    @Test
    void declinesValidH2cOffersAndKeepsServingHttp11WithoutChangingFraming() throws Exception {
        String settings = "AAEAAEAAAAIAAAABAAMAAABkAAQBAAAAAAUAAEAAAAYAAgAA";
        String offer = "Connection: Upgrade, HTTP2-Settings\r\n"
                + "HTTP2-Settings: " + settings + "\r\nUpgrade: h2c\r\n";
        Http1Input decoder = new Http1Input(32);
        ByteBuffer requestAndNext = input(POST + offer + "Content-Length: 3\r\n\r\nabc" + GET);
        Http1Input.Request request = decoder.feed(requestAndNext);
        assertNotNull(request);
        assertEquals("HTTP/1.1", request.protocol());
        assertArrayEquals(wire("abc"), request.body());
        assertTrue(request.keepAlive());
        assertArrayEquals(wire(GET), remaining(requestAndNext));
        assertFalse(decoder.takeContinue());

        String closed = offer.replace("Upgrade, HTTP2-Settings", "http2-settings, CLOSE, upgrade");
        assertFalse(decode(POST + closed + "Content-Length: 0\r\n\r\n", 32).keepAlive());
        reject(POST + offer + "Content-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n", 32, 400);
        reject(POST + offer.replace("h2c", "websocket") + "\r\n", 32, 400);
        reject(POST + offer.replace("Upgrade, HTTP2-Settings", "Upgrade, Content-Length, HTTP2-Settings")
                + "\r\n", 32, 400);
        reject(POST + offer.replace("Upgrade, HTTP2-Settings", "Upgrade, Upgrade, HTTP2-Settings")
                + "\r\n", 32, 400);
        reject(POST + offer.replace("Upgrade, HTTP2-Settings", "Upgrade") + "\r\n", 32, 400);
        reject(POST + offer.replace(settings, "a==") + "\r\n", 32, 400);
        reject(POST + offer.replace(settings, "AAAA") + "\r\n", 32, 400);
        reject(POST + offer + "Upgrade: h2c\r\n\r\n", 32, 400);
        reject(POST + offer + "HTTP2-Settings: " + settings + "\r\n\r\n", 32, 400);
        reject(POST + offer.replace("Upgrade: h2c\r\n", "") + "\r\n", 32, 400);
        reject(POST.replace("HTTP/1.1", "HTTP/1.0") + offer + "\r\n", 32, 400);
    }

    @Test
    void continueIsAuthorizedOnlyAfterTheCompleteValidatedHead() throws Exception {
        String head = POST + "Expect: 100-continue\r\nContent-Length: 3\r\n\r\n";
        Http1Input decoder = new Http1Input(3);
        assertNull(decoder.feed(input(head.substring(0, head.length() - 1))));
        assertFalse(decoder.takeContinue());
        assertNull(decoder.feed(input("\n")));
        assertTrue(decoder.takeContinue());
        assertFalse(decoder.takeContinue());
        Http1Input.Request received = decoder.feed(input("abc"));
        assertArrayEquals(wire("abc"), received.body());
        assertFalse(decoder.takeContinue());

        Http1Input coalesced = new Http1Input(3);
        assertNotNull(coalesced.feed(input(head + "abc")));
        assertFalse(coalesced.takeContinue());
        Http1Input chunked = new Http1Input(3);
        assertNull(chunked.feed(input(CHUNKED.replace("\r\n\r\n", "\r\nExpect: 100-continue\r\n\r\n"))));
        assertTrue(chunked.takeContinue());
        assertArrayEquals(wire("abc"), chunked.feed(input("3\r\nabc\r\n0\r\n\r\n")).body());

        reject(head.replace("localhost", "bad:port"), 3, 400);
        reject(head.replace("Length: 3", "Length: 4"), 3, 413);
        reject(head.replace("100-continue", "unsupported"), 3, 417);
        reject(head.replace("HTTP/1.1", "HTTP/1.0"), 3, 417);
    }

    @Test
    void rejectsSpinFramingAndHostSecurityProbesBeforePublishingARequest() {
        for (String suffix : List.of(
                "Transfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n0\r\n\r\n",
                "Content-Length: 3\r\nContent-Length: 4\r\n\r\nxyz",
                "Content-Length: -1\r\n\r\n",
                "Transfer-Encoding: gzip\r\n\r\n",
                "Transfer-Encoding: chunked\r\n\r\nZ\r\n",
                "Host: attacker.test\r\n\r\n",
                "hOsT: attacker.test\r\n\r\n",
                "Content-Length: 0\r\nContent-Length: 0\r\n\r\n",
                "Content-Length: 0,0\r\n\r\n",
                "Content-Length: +1\r\n\r\n",
                "Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
                "X-Oversized: " + "x".repeat(12000) + "\r\n\r\n")) {
            reject(POST + suffix, 1024, 400);
        }
        for (String host : List.of("localhost,attacker.test", "   ", "example.test:abc",
                ":8080", "localhost:65536", "[gggg]", "localhost:", "::1",
                "example.test%20attacker", "localhost/other")) {
            reject("GET /shared HTTP/1.1\r\nHost: " + host + "\r\n\r\n", 1024, 400);
        }
        reject("GET /shared HTTP/1.1\r\n\r\n", 1024, 400);
    }

    @Test
    void checksWireSyntaxAndOriginFormBeforeAnyBodyAdmission() {
        for (String request : List.of(
                "GET http://localhost/shared HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET //localhost/shared HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET /shared#fragment HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET /bad%zz HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET /bad%00 HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET /bad%FF HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET  /shared HTTP/1.1\r\nHost: localhost\r\n\r\n",
                "GET /shared HTTP/2.0\r\nHost: localhost\r\n\r\n",
                "GET /shared HTTP/1.1\nHost: localhost\n\n",
                "GET /shared HTTP/1.1\rHost: localhost\r\r",
                "GET /shared HTTP/1.1\r\nHost : localhost\r\n\r\n",
                "GET /shared HTTP/1.1\r\nHost: localhost\r\n folded: bad\r\n\r\n",
                "GET /shared HTTP/1.1\r\nHost: localhost\r\nX-Bad: \u0000\r\n\r\n")) {
            reject(request, 16, 400);
        }
    }

    @Test
    void quotasAreCheckedBeforeBufferGrowthAndMalformedChunkFramingFailsClosed() {
        assertInstanceOf(NativeHttp.RequestBodyTooLargeException.class,
                reject(POST + "Content-Length: 9\r\n\r\n", 8, 413).getCause());
        assertInstanceOf(NativeHttp.RequestBodyTooLargeException.class,
                reject(POST + "Content-Length: " + "9".repeat(40) + "\r\n\r\n", 8, 413).getCause());
        reject(CHUNKED + "9\r\n", 8, 413);
        reject(CHUNKED + "ffffffffffffffffffffffffffffffff\r\n", 8, 413);
        reject(CHUNKED + "5\r\nabcde\r\n4\r\n", 8, 413);
        reject(CHUNKED + "1\r\naXX0\r\n\r\n", 8, 400);
        reject(CHUNKED + "1;broken=\"unterminated\r\na\r\n", 8, 400);
        reject(CHUNKED + "1\r\na\r\n0\r\nContent-Length: 1\r\n\r\n", 8, 400);
        reject(CHUNKED + "0\r\nHost: other\r\n\r\n", 8, 400);
        reject(CHUNKED + "1;" + "x".repeat(1024) + "\r\n", 8, 400);
        reject(CHUNKED + "1\r\nx\r\n".repeat(4096) + "0\r\n\r\n", 4096, 413);
        reject(GET.replace("\r\n\r\n", "\r\n" + "X: x\r\n".repeat(100) + "\r\n"),
                8, 400);
        reject(GET.replace("\r\n\r\n", "\r\n" + ("X: " + "a".repeat(8000) + "\r\n").repeat(5) + "\r\n"),
                8, 400);
    }
}
