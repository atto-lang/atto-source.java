package dev.oreslang.parser;

/** Shared lexical boundaries for backticks and pipe templates; no AST dependencies. */
final class TemplateBoundaries {
    static final int MAX_NESTING = 32;
    private static final int MAX_BRACE_NESTING = 256;
    static final int MAX_BLOCK_COMMENT_NESTING = 128;
    static final String BLOCK_COMMENT_OVERFLOW = "block comment nesting exceeds " + MAX_BLOCK_COMMENT_NESTING;
    private static final int MAX_INTERPOLATIONS = 1024;

    static final class Budget {
        private int substitutions;
        private final java.util.function.IntConsumer lineComment;

        Budget() { this(null); }
        Budget(java.util.function.IntConsumer lineComment) {
            this.lineComment = lineComment;
        }

        void hole() {
            if (++substitutions > MAX_INTERPOLATIONS)
                throw syntax("template interpolation count limit exceeded (1024)");
        }
    }

    private TemplateBoundaries() { }

    static void requireDepth(int nesting) {
        if (nesting > MAX_NESTING) throw syntax("template interpolation nesting limit exceeded");
    }

    static int backtickEnd(String source, int from, int nesting, Budget budget, boolean strictRaw) {
        requireDepth(nesting);
        int at = from;
        while (at < source.length()) {
            char c = source.charAt(at);
            if (c == '\\') {
                if (at + 1 >= source.length()) throw syntax("unterminated template escape");
                at += 2;
            } else if (source.startsWith("${", at)) {
                budget.hole();
                at = holeEnd(source, at + 2, nesting + 1, budget, strictRaw) + 1;
            } else if (c == 0x60) {
                return at;
            } else {
                at++;
            }
        }
        throw syntax("unterminated template literal");
    }

    static int holeEnd(String source, int from, int nesting, Budget budget, boolean strictRaw) {
        requireDepth(nesting);
        int braces = 1;
        int at = from;
        while (at < source.length()) {
            char c = source.charAt(at);
            if (c == '"' || c == '\'') {
                at = skipQuoted(source, at + 1, c);
            } else if (PipeTemplateText.hasOpener(source, at)) {
                at = PipeTemplateText.scanTemplate(source, at, nesting + 1, budget).end();
            } else if (c == 0x60) {
                at = backtickEnd(source, at + 1, nesting + 1, budget, strictRaw) + 1;
            } else if (source.startsWith("//", at)) {
                if (budget.lineComment != null) budget.lineComment.accept(at);
                at += 2;
                while (at < source.length() && source.charAt(at) != '\n' && source.charAt(at) != '\r') at++;
            } else if (source.startsWith("/*", at)) {
                at = skipBlockComment(source, at + 2);
            } else if (strictRaw && c == '|') {
                // Existing quote-fenced raw strings are context-sensitive. Do not
                // guess their boundaries in a new pipe-template expression.
                int end = at;
                while (end < source.length() && source.charAt(end) == '|') end++;
                if (end < source.length() && (source.charAt(end) == '"'
                        || source.charAt(end) == '\'' || source.charAt(end) == 0x60))
                    throw syntax("E_PIPE_TEMPLATE_RAW_NESTING_UNSUPPORTED");
                at = end;
            } else if (c == '{') {
                if (++braces > MAX_BRACE_NESTING) throw syntax("template interpolation brace nesting limit exceeded");
                at++;
            } else if (c == '}') {
                if (--braces == 0) return at;
                at++;
            } else {
                at++;
            }
        }
        throw syntax("unterminated template interpolation");
    }

    private static int skipQuoted(String source, int from, char quote) {
        int at = from;
        while (at < source.length()) {
            char c = source.charAt(at++);
            if (c == '\\') {
                if (at == source.length()) throw syntax("unterminated quoted interpolation escape");
                at++;
            } else if (c == quote) {
                return at;
            }
        }
        throw syntax("unterminated quoted string inside interpolation");
    }

    private static int skipBlockComment(String source, int from) {
        int nesting = 1;
        int at = from;
        while (at < source.length()) {
            if (source.startsWith("/*", at)) {
                if (++nesting > MAX_BLOCK_COMMENT_NESTING)
                    throw syntax("template block comment nesting limit exceeded (" + MAX_BLOCK_COMMENT_NESTING + ")");
                at += 2;
            } else if (source.startsWith("*/", at)) {
                at += 2;
                if (--nesting == 0) return at;
            } else at++;
        }
        throw syntax("unterminated comment inside interpolation");
    }

    private static IllegalArgumentException syntax(String detail) {
        return new IllegalArgumentException("Oreslang template error: " + detail);
    }
}
