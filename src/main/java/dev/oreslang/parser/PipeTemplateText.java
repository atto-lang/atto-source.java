package dev.oreslang.parser;

/** Static pipe template slice. Source admission and token locations belong to Lexer. */
final class PipeTemplateText {
    static final int MAX_TAG_BYTES = 64;
    record Span(String value, int end) { }

    private PipeTemplateText() { }

    /** Recognize explicit introducers, even malformed custom tags. */
    static boolean hasOpener(String source, int start) {
        return start >= 0 && (source.startsWith("@|", start) || source.startsWith("@@", start));
    }

    static Span scan(String source, int start) {
        if (!hasOpener(source, start)) throw new IllegalArgumentException("E_PIPE_TEMPLATE_OPENER");
        String tag = "";
        int at = start + 2;
        if (source.charAt(start + 1) == '@') {
            int from = at;
            while (at < source.length() && source.charAt(at) != '|') {
                char ch = source.charAt(at);
                if (ch < 0x21 || ch > 0x7e || ch == '\\')
                    throw new IllegalArgumentException("E_PIPE_TEMPLATE_TAG_CHAR");
                if (at - from == MAX_TAG_BYTES)
                    throw new IllegalArgumentException("E_PIPE_TEMPLATE_FENCE_LIMIT");
                at++;
            }
            if (at == source.length()) throw new IllegalArgumentException("E_PIPE_TEMPLATE_OPENER");
            if (at == from) throw new IllegalArgumentException("E_PIPE_TEMPLATE_EMPTY_TAG");
            tag = source.substring(from, at++);
        }
        String close = tag + "|";
        String escapedClose = tag + "\\|";
        StringBuilder value = new StringBuilder();
        while (at < source.length()) {
            if (source.startsWith(close, at)) return new Span(value.toString(), at + close.length());
            if (!tag.isEmpty() && source.startsWith(escapedClose, at)) {
                value.append(close);
                at += escapedClose.length();
                continue;
            }
            char ch = source.charAt(at);
            if (ch == '\\' && at + 1 < source.length()) {
                char next = source.charAt(at + 1);
                if (next == '\\' || next == '|' || next == '$') {
                    value.append(next);
                    at += 2;
                    continue;
                }
            }
            // Never silently downgrade an interpolated template to a static string.
            if (source.startsWith("${", at))
                throw new IllegalArgumentException("E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED");
            value.append(ch);
            at++;
        }
        throw new IllegalArgumentException("E_PIPE_TEMPLATE_UNTERMINATED");
    }
}
