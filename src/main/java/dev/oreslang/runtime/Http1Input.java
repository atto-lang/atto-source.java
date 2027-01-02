package dev.oreslang.runtime;

import com.sun.net.httpserver.Headers;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * One incremental inbound HTTP/1 message. The owning transport carrier
 * advances this decoder; it performs no socket I/O or guest dispatch.
 * A complete message consumes exactly its own wire bytes.
 */
final class Http1Input {
    private static final int MAX_HEADER_BYTES = 32 * 1024;
    private static final int MAX_HEADER_FIELDS = 100;
    private static final int MAX_FIELD_BYTES = 8192;
    private static final int MAX_TARGET_BYTES = 8192;
    private static final int MAX_REQUEST_LINE = MAX_TARGET_BYTES + 256;
    private static final int MAX_CHUNK_LINE = 1024;
    private static final int MAX_CHUNKS = 4096;
    private static final int MAX_TRAILER_BYTES = 8192;
    private static final int MAX_TRAILER_FIELDS = 64;
    private static final int MAX_BODY_LIMIT = 64 * 1024 * 1024;
    private static final byte[] EMPTY_BODY = new byte[0];

    /** {@code fields} holds every header as name, value pairs in wire order. */
    record Request(String method, String target, URI uri, String protocol, Headers headers,
                   List<String> fields, byte[] body, boolean keepAlive) {}

    /** Bounds the request bytes that all connections of one listener hold together. */
    interface Budget {
        boolean reserve(int bytes);
    }

    static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        private final int status;

        Failure(int status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }

        int status() {
            return status;
        }
    }

    private enum Phase {
        REQUEST_LINE, HEADERS, FIXED_BODY, CHUNK_SIZE, CHUNK_BODY,
        CHUNK_CR, CHUNK_LF, TRAILERS, COMPLETE, FAILED
    }

    private final int bodyLimit;
    private final boolean proxy;
    private final Budget budget;
    private final List<String> fields = new ArrayList<>(24);
    private final Headers headers = new Headers();
    private Phase phase = Phase.REQUEST_LINE;
    private Failure failure;

    private byte[] line = new byte[128];
    private int lineSize;
    private boolean lineCr;
    private int headBytes;
    private int headerFields;
    private int chunkCount;
    private int trailerBytes;
    private int trailerFields;

    private String method;
    private String target;
    private URI uri;
    private String protocol;
    private boolean keepAlive;
    private boolean continuePending;

    private byte[] body = EMPTY_BODY;
    private int bodySize;
    private int fixedLength;
    private int chunkRemaining;

    Http1Input(int bodyLimit) { this(bodyLimit, false, bytes -> true); }

    /** A proxy listener also admits absolute-form targets, and authority-form for CONNECT. */
    Http1Input(int bodyLimit, boolean proxy, Budget budget) {
        if (bodyLimit < 1 || bodyLimit > MAX_BODY_LIMIT) {
            throw new IllegalArgumentException("invalid HTTP request body limit");
        }
        this.bodyLimit = bodyLimit;
        this.proxy = proxy;
        this.budget = budget;
    }

    boolean empty() {
        return headBytes == 0;
    }

    /** A validated expectation produces at most one interim response request. */
    boolean takeContinue() {
        boolean pending = continuePending;
        continuePending = false;
        return pending;
    }

    /**
     * The transport reports a real EOF separately from an empty read.
     * Closing between complete messages is normal; a partial message is not.
     */
    void endOfInput() throws Failure {
        if (phase == Phase.FAILED) {
            throw failure;
        }
        if (!empty() && phase != Phase.COMPLETE) {
            throw bad("incomplete HTTP request at EOF");
        }
    }

    Request feed(ByteBuffer source) throws Failure {
        if (phase == Phase.FAILED) {
            throw failure;
        }
        if (phase == Phase.COMPLETE) {
            throw new IllegalStateException("HTTP request already decoded");
        }
        while (source.hasRemaining()) {
            switch (phase) {
                case REQUEST_LINE -> {
                    String requestLine = readLine(source, MAX_REQUEST_LINE);
                    if (requestLine == null) return null;
                    parseRequestLine(requestLine);
                    phase = Phase.HEADERS;
                }
                case HEADERS -> {
                    String field = readLine(source, MAX_FIELD_BYTES);
                    if (field == null) return null;
                    if (field.isEmpty()) {
                        finishHeaders();
                    } else {
                        if (++headerFields > MAX_HEADER_FIELDS) {
                            throw bad("too many HTTP header fields");
                        }
                        String name = fieldName(field);
                        String value = fieldValue(field, name.length());
                        headers.add(name, value);
                        fields.add(name);
                        fields.add(value);
                    }
                }
                case FIXED_BODY -> {
                    appendBody(source, Math.min(source.remaining(), fixedLength - bodySize),
                            fixedLength);
                    if (bodySize == fixedLength) phase = Phase.COMPLETE;
                }
                case CHUNK_SIZE -> {
                    String size = readLine(source, MAX_CHUNK_LINE);
                    if (size == null) return null;
                    decodeChunkSize(size);
                }
                case CHUNK_BODY -> {
                    int amount = Math.min(source.remaining(), chunkRemaining);
                    appendBody(source, amount, bodyLimit);
                    chunkRemaining -= amount;
                    if (chunkRemaining == 0) phase = Phase.CHUNK_CR;
                }
                case CHUNK_CR -> {
                    if (source.get() != '\r') throw bad("missing chunk CRLF");
                    phase = Phase.CHUNK_LF;
                }
                case CHUNK_LF -> {
                    if (source.get() != '\n') throw bad("missing chunk CRLF");
                    phase = Phase.CHUNK_SIZE;
                }
                case TRAILERS -> {
                    String trailer = readLine(source, MAX_FIELD_BYTES);
                    if (trailer == null) return null;
                    if (trailer.isEmpty()) {
                        phase = Phase.COMPLETE;
                    } else {
                        if (++trailerFields > MAX_TRAILER_FIELDS) {
                            throw bad("too many HTTP trailer fields");
                        }
                        String name = fieldName(trailer);
                        fieldValue(trailer, name.length());
                        if (forbiddenTrailer(name)) throw bad("forbidden HTTP trailer field");
                    }
                }
                default -> throw new IllegalStateException("unexpected HTTP decoder phase");
            }
            if (phase == Phase.COMPLETE) {
                // The body may have accompanied the headers in this same
                // buffer. No interim response is then needed.
                continuePending = false;
                byte[] exactBody = bodySize == body.length ? body : Arrays.copyOf(body, bodySize);
                return new Request(method, target, uri, protocol, headers, fields, exactBody, keepAlive);
            }
        }
        return null;
    }

    private String readLine(ByteBuffer source, int limit) throws Failure {
        while (source.hasRemaining()) {
            int next = source.get() & 0xff;
            if (phase == Phase.REQUEST_LINE || phase == Phase.HEADERS) {
                if (++headBytes > MAX_HEADER_BYTES) throw bad("HTTP head too large");
            } else if (phase == Phase.TRAILERS) {
                if (++trailerBytes > MAX_TRAILER_BYTES) throw bad("HTTP trailers too large");
            }
            if (lineCr) {
                if (next != '\n') throw bad("invalid HTTP line ending");
                String complete = new String(line, 0, lineSize, StandardCharsets.ISO_8859_1);
                lineSize = 0;
                lineCr = false;
                return complete;
            }
            if (next == '\r') {
                lineCr = true;
                continue;
            }
            if (next == '\n') throw bad("invalid HTTP line ending");
            if (lineSize == limit) throw bad("HTTP line too large");
            if (lineSize == line.length) {
                line = Arrays.copyOf(line, Math.min(limit, line.length * 2));
            }
            line[lineSize++] = (byte) next;
        }
        return null;
    }

    private void parseRequestLine(String requestLine) throws Failure {
        int first = requestLine.indexOf(' ');
        int last = requestLine.lastIndexOf(' ');
        if (first <= 0 || last <= first + 1 || last == requestLine.length() - 1) {
            throw bad("invalid HTTP request line");
        }
        String parsedMethod = requestLine.substring(0, first);
        if (!token(parsedMethod)) throw bad("invalid HTTP method");
        String rawTarget = requestLine.substring(first + 1, last);
        if (rawTarget.length() > MAX_TARGET_BYTES) throw bad("HTTP request target too long");
        // The part that a proxy target adds in front of an ordinary origin-form target.
        String target = proxy ? proxyOriginForm(parsedMethod, rawTarget) : rawTarget;
        if (!target.startsWith("/") || target.startsWith("//")) {
            throw bad("only origin-form request targets are supported");
        }
        for (int i = 0; i < target.length(); i++) {
            char ch = target.charAt(i);
            if (ch <= 0x20 || ch >= 0x7f || ch == '\\' || ch == '#') {
                throw bad("invalid HTTP request target");
            }
        }
        String parsedProtocol = requestLine.substring(last + 1);
        if (!parsedProtocol.equals("HTTP/1.1") && !parsedProtocol.equals("HTTP/1.0")) {
            throw bad("unsupported HTTP version");
        }
        URI parsed;
        try {
            parsed = new URI(target);
            if (parsed.isAbsolute() || parsed.getRawAuthority() != null
                    || parsed.getRawFragment() != null || parsed.getRawPath() == null
                    || !parsed.getRawPath().startsWith("/")
                    || !target.equals(parsed.getRawPath()
                        + (parsed.getRawQuery() == null ? "" : "?" + parsed.getRawQuery()))) {
                throw bad("invalid HTTP origin-form target");
            }
            NativeHttp.segments(parsed.getRawPath());
        } catch (URISyntaxException | IllegalArgumentException invalid) {
            throw fail(400, "invalid HTTP request target", invalid);
        }
        method = parsedMethod;
        this.target = rawTarget;
        uri = parsed;
        protocol = parsedProtocol;
    }

    private String proxyOriginForm(String parsedMethod, String rawTarget) throws Failure {
        if (parsedMethod.equals("CONNECT")) {
            int colon = rawTarget.lastIndexOf(':');
            if (colon <= 0 || rawTarget.indexOf('/') >= 0 || !NativeHttp.validHostValue(rawTarget)
                    || colon == rawTarget.length() - 1) throw bad("CONNECT requires an authority-form target");
            return "/";
        }
        if (!rawTarget.regionMatches(true, 0, "http://", 0, 7)) return rawTarget;
        int end = 7;
        while (end < rawTarget.length() && rawTarget.charAt(end) != '/' && rawTarget.charAt(end) != '?') end++;
        if (!NativeHttp.validHostValue(rawTarget.substring(7, end))) throw bad("invalid HTTP absolute-form authority");
        String path = rawTarget.substring(end);
        return path.startsWith("/") ? path : "/" + path;
    }

    private String fieldName(String field) throws Failure {
        int colon = field.indexOf(':');
        if (colon <= 0) throw bad("invalid HTTP header field");
        String name = field.substring(0, colon);
        if (!token(name)) throw bad("invalid HTTP header name");
        return name;
    }

    private String fieldValue(String field, int nameLength) throws Failure {
        int start = nameLength + 1;
        for (int i = start; i < field.length(); i++) {
            char ch = field.charAt(i);
            if ((ch < 0x20 && ch != '\t') || ch == 0x7f) {
                throw bad("invalid HTTP header value");
            }
        }
        int end = field.length();
        while (start < end && ows(field.charAt(start))) start++;
        while (end > start && ows(field.charAt(end - 1))) end--;
        return field.substring(start, end);
    }

    private void finishHeaders() throws Failure {
        try {
            NativeHttp.validateHeadersForAdmission(headers, protocol, bodyLimit);
        } catch (NativeHttp.RequestBodyTooLargeException tooLarge) {
            throw fail(413, "request body too large", tooLarge);
        } catch (NumberFormatException overflow) {
            // The shared validator has already checked decimal syntax.
            // An unrepresentably large decimal length exceeds the quota.
            throw bodyTooLarge();
        } catch (IllegalArgumentException invalid) {
            throw fail(400, "invalid HTTP request headers", invalid);
        }

        validateConnectionHeaders();

        boolean chunked = headers.containsKey("Transfer-Encoding");
        if (method.equals("CONNECT") && proxy && (chunked || headers.containsKey("Content-Length")))
            throw bad("CONNECT carries no body");
        if (!chunked) {
            String length = headers.getFirst("Content-Length");
            fixedLength = length == null ? 0 : Integer.parseInt(length);
        }

        List<String> expectations = headers.get("Expect");
        if (expectations != null) {
            if (expectations.size() != 1) throw bad("ambiguous Expect header");
            if (!protocol.equals("HTTP/1.1")
                    || !expectations.getFirst().equalsIgnoreCase("100-continue")) {
                throw fail(417, "unsupported HTTP expectation", null);
            }
            continuePending = chunked || fixedLength > 0;
        }
        phase = chunked ? Phase.CHUNK_SIZE
                : fixedLength > 0 ? Phase.FIXED_BODY : Phase.COMPLETE;
    }

    private void validateConnectionHeaders() throws Failure {
        keepAlive = protocol.equals("HTTP/1.1");
        boolean persistenceSpecified = false;
        boolean upgradeOption = false;
        boolean settingsOption = false;
        // Any other option names a header for this connection only. A server has
        // no use for it, and a proxy does not pass it on.
        java.util.Set<String> named = new java.util.HashSet<>();
        List<String> connections = headers.get("Connection");
        if (connections != null) {
            if (connections.size() != 1) throw bad("ambiguous Connection header");
            for (String option : connections.getFirst().split(",", -1)) {
                String value = option.trim();
                if (value.equalsIgnoreCase("close") || value.equalsIgnoreCase("keep-alive")) {
                    if (persistenceSpecified) throw bad("ambiguous Connection persistence");
                    persistenceSpecified = true;
                    keepAlive = value.equalsIgnoreCase("keep-alive");
                } else if (value.equalsIgnoreCase("Upgrade") && !upgradeOption) {
                    upgradeOption = true;
                } else if (value.equalsIgnoreCase("HTTP2-Settings") && !settingsOption) {
                    settingsOption = true;
                } else if (!token(value) || framingField(value) || !named.add(value.toLowerCase(java.util.Locale.ROOT))) {
                    throw bad("unsupported or repeated Connection option");
                }
            }
        }
        List<String> upgrades = headers.get("Upgrade");
        List<String> settings = headers.get("HTTP2-Settings");
        // Without the Connection option this connection was not offered an upgrade.
        if (!upgradeOption && !settingsOption) return;

        // An HTTP/1.1 client may offer h2c while sending a complete ordinary
        // request. Decline that offer by serving HTTP/1.1 normally. Admit only
        // the unambiguous offer; other protocol upgrades remain unsupported.
        if (!protocol.equals("HTTP/1.1") || !upgradeOption || !settingsOption
                || upgrades == null || upgrades.size() != 1
                || !upgrades.getFirst().equalsIgnoreCase("h2c")
                || settings == null || settings.size() != 1
                || !validHttp2Settings(settings.getFirst())) {
            throw bad("unsupported or malformed HTTP protocol upgrade offer");
        }
    }

    private static boolean framingField(String name) {
        return name.equalsIgnoreCase("Content-Length") || name.equalsIgnoreCase("Transfer-Encoding")
                || name.equalsIgnoreCase("Host") || name.equalsIgnoreCase("Upgrade")
                || name.equalsIgnoreCase("HTTP2-Settings");
    }

    private static boolean validHttp2Settings(String value) {
        // The HTTP2-Settings header is an unpadded base64url SETTINGS frame
        // payload. Each setting has a two-byte ID and four-byte value.
        // This decoder declines the upgrade, so the settings are never applied.
        if (!value.matches("[A-Za-z0-9_-]*")) return false;
        try {
            return Base64.getUrlDecoder().decode(value).length % 6 == 0;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private void decodeChunkSize(String sizeLine) throws Failure {
        if (++chunkCount > MAX_CHUNKS) throw bodyTooLarge();
        int semicolon = sizeLine.indexOf(';');
        int digits = semicolon < 0 ? sizeLine.length() : semicolon;
        if (digits == 0) throw bad("missing HTTP chunk size");
        int available = bodyLimit - bodySize;
        long size = 0;
        boolean oversized = false;
        for (int i = 0; i < digits; i++) {
            int digit = hex(sizeLine.charAt(i));
            if (digit < 0) throw bad("invalid HTTP chunk size");
            if (!oversized) {
                size = size * 16 + digit;
                oversized = size > available;
            }
        }
        if (semicolon >= 0) validateChunkExtensions(sizeLine, semicolon);
        if (oversized) throw bodyTooLarge();
        chunkRemaining = (int) size;
        phase = chunkRemaining == 0 ? Phase.TRAILERS : Phase.CHUNK_BODY;
    }

    private void validateChunkExtensions(String value, int start) throws Failure {
        int at = start;
        while (at < value.length()) {
            if (value.charAt(at++) != ';') throw bad("invalid HTTP chunk extension");
            at = skipOws(value, at);
            int nameStart = at;
            while (at < value.length() && tokenChar(value.charAt(at))) at++;
            if (at == nameStart) throw bad("missing HTTP chunk extension name");
            at = skipOws(value, at);
            if (at == value.length() || value.charAt(at) == ';') continue;
            if (value.charAt(at++) != '=') throw bad("invalid HTTP chunk extension");
            at = skipOws(value, at);
            if (at < value.length() && value.charAt(at) == '"') {
                at = quotedExtension(value, at + 1);
            } else {
                int valueStart = at;
                while (at < value.length() && tokenChar(value.charAt(at))) at++;
                if (at == valueStart) throw bad("missing HTTP chunk extension value");
            }
            at = skipOws(value, at);
            if (at < value.length() && value.charAt(at) != ';') {
                throw bad("invalid HTTP chunk extension");
            }
        }
    }

    private int quotedExtension(String value, int at) throws Failure {
        while (at < value.length()) {
            char ch = value.charAt(at++);
            if (ch == '"') return at;
            if (ch == '\\') {
                if (at == value.length()) throw bad("incomplete HTTP chunk extension escape");
                ch = value.charAt(at++);
            }
            if ((ch < 0x20 && ch != '\t') || ch == 0x7f) {
                throw bad("invalid HTTP chunk extension value");
            }
        }
        throw bad("unterminated HTTP chunk extension");
    }

    private void appendBody(ByteBuffer source, int amount, int limit) throws Failure {
        int required = bodySize + amount;
        if (required > body.length) {
            int capacity = Math.min(limit, Math.max(required, Math.max(256, body.length * 2)));
            if (!budget.reserve(capacity - body.length)) throw fail(503, "HTTP request body capacity exhausted", null);
            body = Arrays.copyOf(body, capacity);
        }
        source.get(body, bodySize, amount);
        bodySize = required;
    }

    private static boolean forbiddenTrailer(String name) {
        return name.equalsIgnoreCase("Host") || name.equalsIgnoreCase("Content-Length")
                || name.equalsIgnoreCase("Transfer-Encoding")
                || name.equalsIgnoreCase("Connection") || name.equalsIgnoreCase("Trailer")
                || name.equalsIgnoreCase("Expect") || name.equalsIgnoreCase("Upgrade")
                || name.equalsIgnoreCase("HTTP2-Settings");
    }

    static boolean token(String value) {
        if (value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            if (!tokenChar(value.charAt(i))) return false;
        }
        return true;
    }

    private static boolean tokenChar(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                || (ch >= '0' && ch <= '9') || "!#$%&'*+-.^_`|~".indexOf(ch) >= 0;
    }

    private static boolean ows(char ch) {
        return ch == ' ' || ch == '\t';
    }

    private static int skipOws(String value, int at) {
        while (at < value.length() && ows(value.charAt(at))) at++;
        return at;
    }

    private static int hex(char ch) {
        if (ch >= '0' && ch <= '9') return ch - '0';
        if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
        if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
        return -1;
    }

    private Failure bad(String message) {
        return fail(400, message, null);
    }

    private Failure bodyTooLarge() {
        return fail(413, "request body too large", new NativeHttp.RequestBodyTooLargeException());
    }

    private Failure fail(int status, String message, Throwable cause) {
        phase = Phase.FAILED;
        continuePending = false;
        failure = new Failure(status, message, cause);
        return failure;
    }
}
