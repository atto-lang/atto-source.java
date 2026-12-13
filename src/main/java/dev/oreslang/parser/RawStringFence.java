package dev.oreslang.parser;

/** Linear raw-fence scanner; source admission and expression context belong to Lexer. */
final class RawStringFence {
    static final int MAX_PIPES = 32;
    record Span(int payloadStart, int payloadEnd, int end) { }

    private RawStringFence() { }

    /** Return the quote offset, or -1 if the pipe run is not a fence opener. */
    static int quoteOffset(String source, int start) {
        int at = start;
        while (at < source.length() && source.charAt(at) == '|') at++;
        if (at == start || at == source.length()) return -1;
        char quote = source.charAt(at);
        return quote == '\'' || quote == '"' || quote == '`' ? at : -1;
    }

    /** Caller has identified a contiguous pipe run followed by a quote. */
    static Span scan(String source, int start, int quoteOffset) {
        int count = quoteOffset - start;
        if (count < 1 || count > MAX_PIPES) {
            throw new IllegalArgumentException("E_RAW_FENCE_LIMIT: raw fence exceeds 32 pipes");
        }
        char quote = source.charAt(quoteOffset);
        int at = quoteOffset + 1;
        while (at < source.length()) {
            if (source.charAt(at) != quote) {
                at++;
                continue;
            }
            int end = at + 1;
            while (end < source.length() && source.charAt(end) == '|') end++;
            if (end - at - 1 == count) return new Span(quoteOffset + 1, at, end);
            at = end;
        }
        throw new IllegalArgumentException("E_UNTERMINATED_RAW_STRING: unterminated raw string");
    }
}
