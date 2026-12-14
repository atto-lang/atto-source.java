package dev.oreslang.parser;

/** Static pipe template slice. Source admission and token locations belong to Lexer. */
final class PipeTemplateText {
    static final int MAX_HASHES = 32;
    record Span(String value, int end) { }

    private PipeTemplateText() { }

    /** Returns opening pipe position, or -1 for an ordinary annotation. */
    static int openingPipe(String source, int start) {
        if (start < 0 || start >= source.length() || source.charAt(start) != '@') return -1;
        int at = start + 1;
        while (at < source.length() && source.charAt(at) == '#') at++;
        return at < source.length() && source.charAt(at) == '|' ? at : -1;
    }

    static Span scan(String source, int start) {
        int open = openingPipe(source, start);
        if (open < 0) throw new IllegalArgumentException("E_PIPE_TEMPLATE_OPENER");
        int hashes = open - start - 1;
        if (hashes > MAX_HASHES) throw new IllegalArgumentException("E_PIPE_TEMPLATE_FENCE_LIMIT");
        String close = "|" + "#".repeat(hashes);
        StringBuilder value = new StringBuilder();
        int at = open + 1;
        while (at < source.length()) {
            char ch = source.charAt(at);
            if (ch == '\\' && at + 1 < source.length()) {
                char next = source.charAt(at + 1);
                if (next == '\\' || next == '|') {
                    value.append(next);
                    at += 2;
                    continue;
                }
                if (source.startsWith("\\${", at)) {
                    value.append("${");
                    at += 3;
                    continue;
                }
            }
            if (source.startsWith(close, at)) return new Span(value.toString(), at + close.length());
            // Never silently downgrade an interpolated template to a static string.
            if (source.startsWith("${", at)) throw new IllegalArgumentException("E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED");
            value.append(ch);
            at++;
        }
        throw new IllegalArgumentException("E_PIPE_TEMPLATE_UNTERMINATED");
    }
}
