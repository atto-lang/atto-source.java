package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.oreslang.parser.Token.Type.*;

public final class Lexer {
    private static final Map<String, Token.Type> KEYWORDS = new HashMap<>();
    // Bound hostile source while scanning, not only after constructing a name.
    private static final int MAX_QUOTED_SYMBOL_UNITS = 1_024;

    static {
        KEYWORDS.put("define", DEFINE); KEYWORDS.put("class", CLASS); KEYWORDS.put("module", MODULE); KEYWORDS.put("contract", CONTRACT); KEYWORDS.put("conforms", CONFORMS); KEYWORDS.put("namespace", NAMESPACE);
        KEYWORDS.put("import", IMPORT); KEYWORDS.put("export", EXPORT); KEYWORDS.put("from", FROM); KEYWORDS.put("as", AS);
        KEYWORDS.put("extends", EXTENDS); KEYWORDS.put("implements", IMPLEMENTS);
        KEYWORDS.put("try", TRY); KEYWORDS.put("catch", CATCH); KEYWORDS.put("finally", FINALLY);
        KEYWORDS.put("end", END); KEYWORDS.put("fi", FI); KEYWORDS.put("if", IF); KEYWORDS.put("ifnot", IFNOT); KEYWORDS.put("unless", UNLESS); KEYWORDS.put("guard", GUARD); KEYWORDS.put("do", DO);
        KEYWORDS.put("else", ELSE); KEYWORDS.put("then", THEN); KEYWORDS.put("new", NEW); KEYWORDS.put("spawn", SPAWN); KEYWORDS.put("stop", STOP); KEYWORDS.put("done", DONE); KEYWORDS.put("gpu", GPU); KEYWORDS.put("quantum", QUANTUM);
        KEYWORDS.put("await", AWAIT); KEYWORDS.put("rt", RT); KEYWORDS.put("async", ASYNC); KEYWORDS.put("suspends", SUSPENDS); KEYWORDS.put("susp", SUSPENDS); KEYWORDS.put("generator", GENERATOR); KEYWORDS.put("nlex", NLEX); KEYWORDS.put("trap", TRAP); KEYWORDS.put("actor", ACTOR); KEYWORDS.put("isoactor", ISOACTOR); KEYWORDS.put("def", DEF); KEYWORDS.put("fnc", FNC); KEYWORDS.put("routine", ROUTINE);
        KEYWORDS.put("while", WHILE); KEYWORDS.put("for", FOR); KEYWORDS.put("of", OF); KEYWORDS.put("loop", LOOP); KEYWORDS.put("block", BLOCK); KEYWORDS.put("break", BREAK); KEYWORDS.put("continue", CONTINUE); KEYWORDS.put("yield", YIELD); KEYWORDS.put("super", SUPER); KEYWORDS.put("elseif", ELSEIF); KEYWORDS.put("elif", ELSEIF); KEYWORDS.put("switch", SWITCH); KEYWORDS.put("over", OVER); KEYWORDS.put("match", MATCH); KEYWORDS.put("matches", MATCHES); KEYWORDS.put("is", IS); KEYWORDS.put("default", DEFAULT);
        KEYWORDS.put("eq", EQ); KEYWORDS.put("neq", NEQ);
        KEYWORDS.put("nb", NB); KEYWORDS.put("select", SELECT); KEYWORDS.put("readch", READCH); KEYWORDS.put("writech", WRITECH);
        KEYWORDS.put("cb", CB); KEYWORDS.put("shared", SHARED); KEYWORDS.put("untrusted", UNTRUSTED);
        KEYWORDS.put("type", TYPE); KEYWORDS.put("types", TYPES); KEYWORDS.put("typeof", TYPEOF); KEYWORDS.put("interface", INTERFACE); KEYWORDS.put("trait", TRAIT); KEYWORDS.put("struct", STRUCT); KEYWORDS.put("impl", IMPL); KEYWORDS.put("abstract", ABSTRACT);
        KEYWORDS.put("void", VOID); KEYWORDS.put("static", STATIC); KEYWORDS.put("pub", PUB); KEYWORDS.put("private", PRIVATE);
        KEYWORDS.put("return", RETURN); KEYWORDS.put("defer", DEFER);
        // Future typed unsafe boundary: reserved, never a generic guest identifier.
        KEYWORDS.put("unsafe", UNSAFE);
        // Reserved until compiler-checked typed effects and source lowering exist.
        KEYWORDS.put("throw", THROW); KEYWORDS.put("raise", RAISE);
        KEYWORDS.put("panic", PANIC); KEYWORDS.put("recover", RECOVER); KEYWORDS.put("val", VAL); KEYWORDS.put("const", CONST);
        KEYWORDS.put("let", LET); KEYWORDS.put("mut", MUT); KEYWORDS.put("self", SELF); KEYWORDS.put("true", TRUE); KEYWORDS.put("false", FALSE);
        KEYWORDS.put("null", NULL); KEYWORDS.put("obj", OBJ); KEYWORDS.put("arr", ARR);
        // Accelerator/host execution domains are reserved even before backend lowering.
        // They must not be interpreted as ordinary CPU-side identifiers or calls.
        KEYWORDS.put("gpu", GPU); KEYWORDS.put("cpu", CPU); KEYWORDS.put("quantum", QUANTUM);
    }

    private final String source;
    private final List<Token> tokens = new ArrayList<>();
    private int start;
    private int current;
    private int line = 1;
    private int column = 1;
    private int startColumn = 1;

    private final java.util.function.IntConsumer lineComment;

    public Lexer(String source) { this(source, null); }

    private Lexer(String source, java.util.function.IntConsumer lineComment) {
        this.source = source == null ? "" : source;
        this.lineComment = lineComment;
    }

    /** Report the opening slash of each line comment, including interpolation expressions. */
    public static void visitLineComments(String source, java.util.function.IntConsumer visitor) {
        new Lexer(source, java.util.Objects.requireNonNull(visitor)).scan();
    }

    public List<Token> scan() { return scan(false); }

    // Only the dedicated SQL inspection unit uses this contextual boundary.
    // The full source admission preflight still runs before any tokens.
    record SqlInspectionPrefix(List<Token> tokens, int suffixStart) { }

    SqlInspectionPrefix scanSqlInspectionPrefix() {
        var prefix = scan(true);
        return new SqlInspectionPrefix(prefix, current);
    }

    private List<Token> scan(boolean stopAtSqlInspectionSuffix) {
        // A scan must not reuse tokens or cursors from an earlier pass.
        // This also resets partially emitted tokens after a parser-facing error.
        tokens.clear();
        start = 0;
        current = 0;
        line = 1;
        column = 1;
        startColumn = 1;
        SourceAdmissionV1.validate(source);
        while (!isAtEnd()) {
            start = current;
            startColumn = column;
            int priorSize = tokens.size();
            scanToken();
            if (stopAtSqlInspectionSuffix && tokens.size() == priorSize + 1
                    && tokens.getLast().type() == IDENT
                    && tokens.getLast().lexeme().equals("sql")
                    && (priorSize == 0 || tokens.get(priorSize - 1).type() == END)) {
                break;
            }
        }
        tokens.add(new Token(EOF, "", line, column));
        return List.copyOf(tokens);
    }

    private void scanToken() {
        char c = advance();
        switch (c) {
            case '(' -> add(LPAREN); case ')' -> add(RPAREN); case '{' -> add(LBRACE); case '}' -> add(RBRACE);
            case '[' -> add(LBRACKET); case ']' -> add(RBRACKET); case ',' -> add(COMMA);
            case '.' -> {
                if (match('.')) {
                    add(match('.') ? ELLIPSIS : RANGE_DOTS);
                } else add(DOT);
            }
            case ';' -> add(SEMICOLON); case ':' -> add(match(':') ? DOUBLE_COLON : match('=') ? COLON_ASSIGN : COLON); case '?' -> add(match('=') ? FALLIBLE_BIND : QUESTION); case '@' -> annotationOrPipeTemplate(); case '`' -> template(); case '+' -> add(PLUS);
            case '*' -> add(STAR); case '%' -> add(PERCENT); case '|' -> pipeOrRawString(); case '&' -> add(AMP);
            case '^' -> add(CARET); case '~' -> add(TILDE); case '•' -> add(BULLET);
            case '$' -> {
                if (!isAtEnd() && isIdentPart(source.codePointAt(current)))
                    throw error("unexpected character '$'");
                add(DOLLAR);
            }
            case '⧖', '∂' -> add(SUSPENDS);
            case '-' -> add(match('>') ? ARROW : MINUS);
            // AttoLang !eq is a single contiguous inequality token. Use the
            // canonical NEQ token kind so precedence and typed backend lowering
            // are identical to the word 'neq', without a runtime rewrite.
            // A following identifier character prevents prefix tokenization.
            case '¬' -> add(UNICODE_NOT);
            case '!' -> {
                if (match('=')) add(BANG_EQUAL); // .ores legacy != remains valid
                else if (source.startsWith("eq", current)
                        && (current + 2 == source.length()
                            || !isIdentPart(source.codePointAt(current + 2)))) {
                    advance();
                    advance();
                    add(NEQ);
                } else addBang();
            }
            case '=' -> add(match('>') ? FAT_ARROW : match('=') ? EQUAL_EQUAL : EQUAL);
            case '<' -> add(match('|') ? PIPE_REVERSE : match('=') ? LTE : LT); case '>' -> add(match('=') ? GTE : GT);
            case '/' -> {
                if (match('/')) {
                    if (lineComment != null) lineComment.accept(start);
                    while (peek() != '\n' && peek() != '\r' && !isAtEnd()) advance();
                }
                else if (match('*')) blockComment();
                else add(SLASH);
            }
            case ' ', '\t', '\u000b', '\f' -> { }
            case '\r' -> { match('\n'); newline(); }
            case '\n' -> newline();
            case '"', '\'' -> string(c);
            case '#' -> {
                if (peek() == '!' && peekNext() == '[') {
                    advance();
                    advance();
                    add(INNER_ATTRIBUTE_OPEN);
                } else symbol();
            }
            default -> {
                if (isDigit(c)) number();
                else if (isIdentStart(source.codePointAt(start))) {
                    if (Character.isHighSurrogate(c)) advance();
                    identifier();
                }
                else throw error("unexpected character '" + c + "'");
            }
        }
    }

    /** Hash only introduces Symbol literals; colon remains a field/type separator. */
    private void symbol() {
        if (peek() == '"' || peek() == '\'') {
            symbolQuoted(advance());
            return;
        }
        if (!asciiSymbolStart(peek())) {
            throw error("expected Symbol name immediately after '#'");
        }
        int nameStart = current;
        do {
            advance();
        } while (asciiSymbolPart(peek()));
        if (current - nameStart > 128) {
            throw error("unquoted Symbol literal exceeds 128 ASCII bytes");
        }
        tokens.add(new Token(SYMBOL_LITERAL, source.substring(nameStart, current), line, startColumn));
    }

    /** Quoted Symbol escapes are strict, unlike legacy ordinary string escapes. */
    private void symbolQuoted(char quote) {
        StringBuilder value = new StringBuilder();
        while (!isAtEnd() && peek() != quote) {
            char ch = advance();
            if (ch == '\n' || ch == '\r') {
                throw error("raw newline in quoted Symbol literal");
            }
            if (ch == '\\') {
                if (isAtEnd()) throw error("unterminated quoted Symbol escape");
                char escaped = advance();
                ch = switch (escaped) {
                    case 'u' -> unicodeEscape();
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    case '"', '\'', '\\' -> escaped;
                    default -> throw error("invalid quoted Symbol escape");
                };
            }
            value.append(ch);
            if (value.length() > MAX_QUOTED_SYMBOL_UNITS) {
                throw error("quoted Symbol name exceeds normalization budget");
            }
        }
        if (isAtEnd()) throw error("unterminated quoted Symbol literal");
        advance();
        String key = dev.oreslang.runtime.OresSymbol.normalizeAndValidate(value.toString());
        tokens.add(new Token(SYMBOL_LITERAL, key, line, startColumn));
    }

    private static boolean asciiSymbolStart(char c) {
        return c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean asciiSymbolPart(char c) {
        return asciiSymbolStart(c) || c >= '0' && c <= '9';
    }

    private void blockComment() {
        int depth = 1;
        while (depth > 0) {
            if (isAtEnd()) throw error("unterminated block comment");
            char c = advance();
            if (c == '\r') { match('\n'); newline(); }
            else if (c == '\n') newline();
            else if (c == '/' && match('*')) {
                if (++depth > TemplateBoundaries.MAX_BLOCK_COMMENT_NESTING) {
                    // Both characters of the offending opener have been consumed.
                    throw errorAt(column - 2, TemplateBoundaries.BLOCK_COMMENT_OVERFLOW);
                }
            }
            else if (c == '*' && match('/')) depth--;
        }
    }

    // A narrow first slice: only unambiguous value-start contexts. In particular,
    // GT, LBRACE and PIPE are not admission contexts: checked providers, records
    // and lambda delimiters need parser-aware disambiguation in a later slice.
    private boolean rawFenceValueStart() {
        if (tokens.isEmpty()) return true;
        return switch (tokens.get(tokens.size() - 1).type()) {
            case EQUAL, COLON_ASSIGN, RETURN, LPAREN, COMMA -> true;
            default -> false;
        };
    }

    private void pipeOrRawString() {
        int quoteOffset = rawFenceValueStart() ? RawStringFence.quoteOffset(source, start) : -1;
        if (quoteOffset < 0) {
            add(match('>') ? PIPE_FORWARD : PIPE);
            return;
        }
        int tokenLine = line;
        RawStringFence.Span span;
        try {
            span = RawStringFence.scan(source, start, quoteOffset);
        } catch (IllegalArgumentException e) {
            throw error(e.getMessage());
        }
        while (current < span.end()) {
            char c = advance();
            if (c == '\r') { match('\n'); newline(); }
            else if (c == '\n') newline();
        }
        // Raw payload is already source-admitted and must not be escape-decoded.
        // Do not mark it as an ordinary quote-spelled label.
        tokens.add(new Token(STRING, source.substring(span.payloadStart(), span.payloadEnd()),
                tokenLine, startColumn));
    }

    private void annotationOrPipeTemplate() {
        if (!PipeTemplateText.hasOpener(source, start)) {
            add(AT);
            return;
        }
        int tokenLine = line;
        PipeTemplateText.TemplateSpan span;
        try {
            span = PipeTemplateText.scanTemplate(source, start, 0, new TemplateBoundaries.Budget(lineComment));
        } catch (IllegalArgumentException e) {
            throw error(e.getMessage());
        }
        while (current < span.end()) {
            char c = advance();
            if (c == '\r') { match('\n'); newline(); }
            else if (c == '\n') newline();
        }
        // Dynamic pipe templates use the existing checked template AST path.
        // The canonical payload is lexical data, never reinterpreted as a raw String token.
        tokens.add(new Token(span.dynamic() ? TEMPLATE_LITERAL : STRING,
                span.value(), tokenLine, startColumn));
    }

    private void template() {
        int tokenLine = line;
        int end = TemplateBoundaries.backtickEnd(source, current, 0,
                new TemplateBoundaries.Budget(lineComment), false);
        String contents = source.substring(start + 1, end);
        while (current <= end) {
            char c = advance();
            if (c == '\r') { match('\n'); newline(); }
            else if (c == '\n') newline();
        }
        tokens.add(new Token(TEMPLATE_LITERAL, contents, tokenLine, startColumn));
    }

    private void string(char quote) {
        int tokenLine = line;
        StringBuilder value = new StringBuilder();
        while (!isAtEnd() && peek() != quote) {
            char c = advance();
            if (c == '\r') {
                newline();
                value.append('\r');
                if (match('\n')) value.append('\n');
                continue;
            }
            if (c == '\n') { newline(); value.append('\n'); continue; }
            if (c == '\\') {
                if (isAtEnd()) throw error("E_SYNTAX: unterminated string escape");
                char escaped = advance();
                value.append(switch (escaped) {
                    case 'u' -> unicodeEscape();
                    case 'n' -> '\n'; case 'r' -> '\r'; case 't' -> '\t'; case '"' -> '"'; case '\'' -> '\''; case '\\' -> '\\'; default -> escaped;
                });
            } else value.append(c);
        }
        if (isAtEnd()) throw error("E_SYNTAX: unterminated string");
        advance();
        validateDecodedUnicode(value, "string");
        tokens.add(new Token(STRING, value.toString(), tokenLine, startColumn, quote));
    }

    private void validateDecodedUnicode(CharSequence value, String kind) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw error(kind + " contains unpaired Unicode surrogate");
                }
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                throw error(kind + " contains unpaired Unicode surrogate");
            }
        }
    }

    private char unicodeEscape() {
        int code = 0;
        for (int i = 0; i < 4; i++) {
            if (isAtEnd()) throw error("incomplete Unicode escape");
            char digit = advance();
            int hex = digit >= '0' && digit <= '9' ? digit - '0'
                    : digit >= 'a' && digit <= 'f' ? digit - 'a' + 10
                    : digit >= 'A' && digit <= 'F' ? digit - 'A' + 10 : -1;
            if (hex < 0) throw error("invalid Unicode escape");
            code = (code << 4) | hex;
        }
        return (char) code;
    }

    private void number() {
        // 0b / 0o / 0x integer literals (with '_' separators between digits).
        if (source.charAt(start) == '0' && (peek() == 'b' || peek() == 'B' || peek() == 'o'
                || peek() == 'O' || peek() == 'x' || peek() == 'X')) {
            char mark = Character.toLowerCase(peek());
            String allowed = mark == 'b' ? "01" : mark == 'o' ? "01234567" : "0123456789abcdefABCDEF";
            advance();
            if (allowed.indexOf(peek()) < 0) throw error("malformed 0" + mark + " integer literal");
            while (allowed.indexOf(peek()) >= 0 || peek() == '_') {
                if (peek() == '_' && allowed.indexOf(peekNext()) < 0) {
                    throw error("malformed 0" + mark + " integer separator");
                }
                advance();
            }
            if (isIdentPart(peek())) throw error("malformed 0" + mark + " integer literal");
            add(INT);
            return;
        }
        // All decimal runs use one lexical separator rule, including actor
        // configuration integers, floating-point fractions, imaginary
        // literals and exponents. Never normalize malformed input in the
        // parser or let other grammar productions admit it accidentally.
        decimalDigits("integer");
        // A tuple element index after '.' is a decimal integer, so `t.0.1`
        // is `t . 0 . 1`, not `t . 0.1` (atto-spec open-surface-forms Q1).
        boolean tupleIndex = !tokens.isEmpty() && tokens.getLast().type() == DOT
                && start > 0 && source.charAt(start - 1) == '.';
        if (tupleIndex && !isIdentPart(peek())) {
            add(INT);
            return;
        }
        boolean floating = false;
        if (peek() == '.' && isDigit(peekNext())) {
            floating = true;
            advance();
            decimalDigits("fractional");
        }
        if (peek() == 'e' || peek() == 'E') {
            floating = true;
            advance();
            if (peek() == '+' || peek() == '-') advance();
            if (!isDigit(peek())) throw error("malformed exponent");
            decimalDigits("exponent");
        }
        if (peek() == 'i') { advance(); add(IMAG); }
        else add(floating ? FLOAT : INT);
    }

    /** Called after the first digit in a run is known to exist. */
    private void decimalDigits(String part) {
        while (isDigit(peek()) || peek() == '_') {
            if (peek() == '_' && !isDigit(peekNext())) {
                throw error("malformed " + part + " separator");
            }
            advance();
        }
    }

    private static boolean isBangKeyword(String text) {
        return switch (text) {
            case "trap", "throw", "raise", "panic", "copy", "take", "move",
                 "borrow", "share", "mut", "pin", "drop", "pipe", "rpipe", "stop", "expand",
                 "checkpoint", "fork", "migrate", "hibernate", "restore", "suspend", "resume", "terminate" -> true;
            default -> false;
        };
    }

    private void identifier() {
        while (!isAtEnd() && isIdentPart(source.codePointAt(current))) {
            int count = Character.charCount(source.codePointAt(current));
            for (int i = 0; i < count; i++) advance();
        }
        String text = source.substring(start, current);
        if (text.equals("fail") && !tokens.isEmpty() && tokens.getLast().type() == RT) {
            throw diagnostic("E_REMOVED_RT_FAIL", "use typed throw! or raise!", current);
        }
        if ((text.equals("lt") || text.equals("lifetime")) && peek() == '!') {
            int next = current + 1;
            while (next < source.length() && " \t\r\n\u000b\f".indexOf(source.charAt(next)) >= 0) next++;
            if (next < source.length() && source.charAt(next) == '(') {
                throw diagnostic("E_LIFETIME_CONTEXT",
                        "declare lt! a in the signature and use lt=a on borrowed types", current + 1);
            }
        }
        // Keep contextual bare identifiers and inequality tokens unchanged.
        if (isBangKeyword(text)
                && peek() == '!' && peekNext() != '='
                && !(source.startsWith("!eq", current)
                    && (current + 3 == source.length() || !isIdentPart(source.codePointAt(current + 3))))) {
            int after = current + (text.equals("copy") && peekNext() == '!'
                    || text.equals("trap") && peekNext() == '?' ? 2 : 1);
            if (after >= source.length() || " \t\r\n\u000b\f".indexOf(source.charAt(after)) < 0) {
                throw diagnostic("E_BANG_KEYWORD_WHITESPACE", "whitespace required after bang keyword", after);
            }
        }

        // Both 'nb' and 'select' are already reserved, so this spelling cannot
        // change the meaning of a legal subtraction expression. Critical and
        // pipeline compounds are instead recognized only in declaration
        // context by the parser: both halves may be ordinary variable names.
        if (text.equals("nb") && source.startsWith("-select", current)
                && (current + 7 == source.length()
                    || (source.charAt(current + 7) != '-'
                        && !isIdentPart(source.codePointAt(current + 7))))) {
            add(NB);
            advance(); // ASCII hyphen-minus, U+002D
            int keywordColumn = column;
            for (int i = 0; i < 6; i++) advance();
            tokens.add(new Token(SELECT, "select", line, keywordColumn));
            return;
        }
        // `nb! readch ch` is `nb readch ch`. Anywhere else the mark stays a token of its own.
        if (text.equals("nb") && peek() == '!') {
            int after = current + 1;
            while (after < source.length() && Character.isWhitespace(source.charAt(after))) after++;
            if (source.startsWith("readch", after) || source.startsWith("writech", after)) advance();
        }
        Token.Type type = KEYWORDS.getOrDefault(text, IDENT);
        // Only `stop!` is reserved; bare `stop` is an ordinary name.
        if (type == STOP && (peek() != '!' || peekNext() == '='
                || (source.startsWith("!eq", current)
                    && (current + 3 == source.length()
                        || !isIdentPart(source.codePointAt(current + 3)))))) {
            type = IDENT;
        }
        // Bang-suffixed exceptional control and the mut alias use existing token kinds.
        // Preserve != and !eq, and do not consume an unrelated logical-not.
        if ((type == TRAP || type == THROW || type == RAISE || type == PANIC || type == MUT)
                && peek() == '!' && peekNext() != '='
                && !(source.startsWith("!eq", current)
                    && (current + 3 == source.length()
                        || !isIdentPart(source.codePointAt(current + 3))))) {
            advance();
            // trap!? keeps an Option instead of turning None into an Err.
            if (type == TRAP && peek() == '?') advance();
        }
        // A name after a dot is a member, never a type, and keeps its spelling. The dot of `end.` is a terminator.
        int n = tokens.size();
        if (type == IDENT && (n == 0 || tokens.get(n - 1).type() != DOT
                || n > 1 && tokens.get(n - 2).type() == END)) {
            tokens.add(new Token(IDENT, dev.oreslang.types.PrimitiveSpelling.canonical(text),
                    line, startColumn, '\0', false, text.length()));
            return;
        }
        add(type);
    }

    private boolean isAtEnd() { return current >= source.length(); }
    private char advance() { char c = source.charAt(current++); column++; return c; }
    private boolean match(char expected) {
        if (isAtEnd() || source.charAt(current) != expected) return false;
        current++; column++; return true;
    }
    private char peek() { return isAtEnd() ? '\0' : source.charAt(current); }
    private char peekNext() { return current + 1 >= source.length() ? '\0' : source.charAt(current + 1); }
    private void newline() { line++; column = 1; }
    /** Preserve immediate trivia provenance before the scanner skips comments. */
    private void addBang() {
        boolean whitespace = switch (peek()) {
            case ' ', '\t', '\r', '\n', '\f', '\u000b' -> true;
            default -> false;
        };
        tokens.add(new Token(BANG, "!", line, startColumn, '\0', whitespace));
    }

    private void add(Token.Type type) { tokens.add(new Token(type, source.substring(start, current), line, startColumn)); }
    private boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    private boolean isIdentStart(int c) { return Character.isLetter(c) || c == '_' || c == 0x3007; }
    private boolean isIdentPart(int c) { return isIdentStart(c) || (c >= '0' && c <= '9'); }
    /** Half-open UTF-16 offsets into the exact input passed to this lexer. */
    public static final class SourceDiagnostic extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        public final String code;
        public final int startOffset;
        public final int endOffset;

        private SourceDiagnostic(String code, String rendered, int start, int end) {
            super(rendered);
            this.code = code;
            this.startOffset = start;
            this.endOffset = end;
        }
    }

    private SourceDiagnostic diagnostic(String code, String message, int end) {
        return new SourceDiagnostic(code, error(code + ": " + message).getMessage(), start, end);
    }

    private IllegalArgumentException error(String message) {
        return errorAt(startColumn, message);
    }
    private IllegalArgumentException errorAt(int errorColumn, String message) {
        return new IllegalArgumentException("Oreslang lexer error at " + line + ":" + errorColumn + ": " + message);
    }
}
