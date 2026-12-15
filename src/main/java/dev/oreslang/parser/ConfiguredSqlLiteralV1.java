package dev.oreslang.parser;

/** Restricted checked-SQL inspection suffix, not general expression syntax. */
final class ConfiguredSqlLiteralV1 {
    record Literal(String payload, boolean trim, int next) { }
    private final String source;
    private int at;
    private ConfiguredSqlLiteralV1(String source, int at) { this.source = source; this.at = at; }

    static Literal parse(String source, int at) {
        return new ConfiguredSqlLiteralV1(source, at).parse();
    }
    private Literal parse() {
        expect('<');
        space();
        boolean trim = false;
        if (word("Postgres")) {
            space();
            if (take(',')) { space(); trim = trimOption(); }
        } else if (peek() != '>') {
            trim = trimOption();
        }
        space();
        expect('>');
        // The opener must be adjacent to the completed angle list.
        int start = at;
        String value;
        if (PipeTemplateText.hasOpener(source, start)) {
            // The enclosing inspection unit owns source admission, schema
            // identity and checked query parsing. This is a lexical slice:
            // dynamic holes must not become executable SQL text.
            var span = PipeTemplateText.scan(source, start);
            value = span.value();
            at = span.end();
        } else {
            int q = at;
            while (q < source.length() && source.charAt(q) == '|') q++;
            if (q >= source.length()) throw error("missing literal");
            char quote = source.charAt(q);
            if (quote != '\'' && quote != '"' && (q == start || quote != '`'))
                throw error("expected quoted, raw-fenced or pipe template literal");
            if (q > start) {
                var span = RawStringFence.scan(source, start, q);
                value = source.substring(span.payloadStart(), span.payloadEnd());
                at = span.end();
            } else {
                at++;
                int body = at;
                while (at < source.length() && source.charAt(at) != quote) {
                    // This restricted inspection profile does not decode escapes.
                    if (source.charAt(at) == '\\') throw error("use raw fence for escapes");
                    at++;
                }
                if (at == source.length()) throw error("unterminated literal");
                value = source.substring(body, at++);
            }
        }
        if (trim) {
            int left = 0, right = value.length();
            while (left < right && whitespace(value.charAt(left))) left++;
            while (right > left && whitespace(value.charAt(right - 1))) right--;
            value = value.substring(left, right);
        }
        return new Literal(value, trim, at);
    }
    private boolean trimOption() {
        if (!word("trim")) throw error("unsupported dialect or option");
        space(); expect('='); space();
        if (word("true")) return true;
        if (word("false")) return false;
        throw error("trim must be a constant boolean");
    }
    private boolean word(String word) {
        if (!source.startsWith(word, at)) return false;
        int end = at + word.length();
        if (end < source.length() && Character.isUnicodeIdentifierPart(source.codePointAt(end))) return false;
        at = end;
        return true;
    }
    private char peek() { return at < source.length() ? source.charAt(at) : '\0'; }
    private boolean take(char c) { if (peek() != c) return false; at++; return true; }
    private void expect(char c) { if (!take(c)) throw error("expected " + c); }
    private void space() { while (at < source.length() && whitespace(source.charAt(at))) at++; }
    private static boolean whitespace(char c) { return c == ' ' || c == '\t' || c == '\r' || c == '\n'; }
    private static IllegalArgumentException error(String message) {
        return new IllegalArgumentException("E_SQL_TEMPLATE_PROFILE: " + message);
    }
}
