package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;

/** Candidate bounded encoder only: no sink, permissions, reflection or guest lowering. */
public final class DebugScalarRecord {
    private DebugScalarRecord() { }
    public static final int MAX_BYTES = 4096;

    /** Immutable compiler-owned host metadata, never an actor heap reference. */
    public record Site(String path, int line, int column, String approvedExpression) {
        public Site {
            if (approvedExpression != null && approvedExpression.length() > 8192)
                throw new IllegalArgumentException("debug metadata exceeds source budget");
            if (approvedExpression == null) location(path, line, column);
            else integer(path, line, column, approvedExpression, 0);
        }
    }
    private static final String TRUNCATED = "...[truncated]";

    public static byte[] location(String path, int line, int column) {
        return (prefix(path, line, column) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] integer(String path, int line, int column, String approvedExpression, long value) {
        return encode(path, line, column, approvedExpression, Long.toString(value));
    }

    public static byte[] bool(String path, int line, int column, String approvedExpression, boolean value) {
        return encode(path, line, column, approvedExpression, Boolean.toString(value));
    }

    private static String prefix(String path, int line, int column) {
        if (path == null || path.isEmpty() || path.length() > 512 || line < 1 || column < 1)
            throw new IllegalArgumentException("invalid debug source site");
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals(".."))
                throw new IllegalArgumentException("invalid logical debug path");
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                        || c == '.' || c == '_' || c == '-'))
                    throw new IllegalArgumentException("invalid logical debug path");
            }
        }
        return "[" + path + ":" + line + ":" + column + "]";
    }

    // The caller must provide compiler-approved, already privacy-filtered source text.
    // This encoder cannot authenticate source paths or decide which data is secret.
    private static byte[] encode(String path, int line, int column, String expression, String scalar) {
        if (expression == null || expression.isEmpty())
            throw new IllegalArgumentException("missing approved expression");
        String head = prefix(path, line, column) + " ";
        String tail = " = " + scalar + "\n";
        int budget = MAX_BYTES - head.length() - tail.length() - TRUNCATED.length();
        StringBuilder text = new StringBuilder(head);
        int i = 0;
        while (i < expression.length()) {
            int cp = expression.codePointAt(i);
            String piece;
            int bytes;
            if (cp >= 0xd800 && cp <= 0xdfff)
                throw new IllegalArgumentException("invalid expression Unicode");
            if (cp == '\\') { piece = "\\\\"; bytes = 2; }
            else if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT
                    || cp == 0x2028 || cp == 0x2029) {
                piece = "\\u{" + Integer.toHexString(cp) + "}";
                bytes = piece.length();
            } else {
                piece = new String(Character.toChars(cp));
                bytes = cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            }
            if (bytes > budget) break;
            text.append(piece);
            budget -= bytes;
            i += Character.charCount(cp);
        }
        if (i < expression.length()) text.append(TRUNCATED);
        return text.append(tail).toString().getBytes(StandardCharsets.UTF_8);
    }
}
