package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Immutable, host-approved source snapshot for the closed scalar dbg pilot. */
final class DebugSourceGrant {
    private static final int MAX_SOURCE = 16384;
    private static final int MAX_EXCERPT = 512;
    private final String source;
    private final String path;
    private final String digest;

    record Site(String path, int line, int column, String expression, String sourceSha256) { }

    DebugSourceGrant(String source, String path, String expectedSha256) {
        if (source == null || source.isEmpty() || source.length() > MAX_SOURCE)
            throw invalid();
        if (path == null || path.length() > 512 || !path.matches("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*"))
            throw invalid();
        for (String segment : path.split("/")) if (segment.equals(".") || segment.equals("..")) throw invalid();
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == 0 || Character.isLowSurrogate(c)) throw invalid();
            if (Character.isHighSurrogate(c) && (++i >= source.length() || !Character.isLowSurrogate(source.charAt(i)))) throw invalid();
        }
        String actual = sha256(source);
        if (!actual.equals(expectedSha256)) throw invalid();
        this.source = source;
        this.path = path;
        this.digest = actual;
    }

    static String sha256(String source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    // Do not accept snippets or coordinates from an external caller as a grant.
    // The compiler supplies offsets from the fresh parse of this exact snapshot.
    Site site(int start, int end, int line, int column, int operandStart, int operandEnd) {
        if (start < 0 || end <= start || end > source.length() || end - start > MAX_EXCERPT ||
                !source.startsWith("expand!", start) || source.charAt(end - 1) != ')') throw invalid();
        int actualLine = 1, actualColumn = 1;
        for (int i = 0; i < start;) {
            int cp = source.codePointAt(i); i += Character.charCount(cp);
            if (i > start) throw invalid();
            if (cp == '\r') {
                if (i < start && source.charAt(i) == '\n') i++;
                actualLine++; actualColumn = 1;
            } else if (cp == '\n') { actualLine++; actualColumn = 1; }
            else actualColumn++;
        }
        if (actualLine != line || actualColumn != column) throw invalid();
        if (operandStart == -1 && operandEnd == -1) {
            if (!source.substring(start, end).matches("expand!\\s+dbg\\s*\\(\\s*\\)")) throw invalid();
            return new Site(path, line, column, null, digest);
        }
        if (operandStart <= start || operandEnd <= operandStart || operandEnd >= end ||
                !source.substring(start, operandStart).matches("expand!\\s+dbg\\s*\\(\\s*syntax\\s+expr\\s+") ||
                !source.substring(operandEnd, end).matches("\\s*\\)")) throw invalid();
        String expression = source.substring(operandStart, operandEnd);
        // A deliberately narrow privacy gate: no identifiers except grammar
        // words, strings, comments, symbols, member names, or control text.
        // AST admission independently constrains the semantics of these tokens.
        if (!expression.matches("(?:[0-9_+*()?!:\\- \\t\\r\\n]|(?:true|false|expand|dbg|syntax|expr)\\b)+")) throw invalid();
        return new Site(path, line, column, expression, digest);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("DBG_SOURCE_GRANT_INVALID: source, logical path, or approved scalar span rejected");
    }
}
