package dev.oreslang.parser;

public record Token(Type type, String lexeme, int line, int column, char stringQuote,
                    boolean asciiWhitespaceAfterBang, int sourceLength) {
    public Token(Type type, String lexeme, int line, int column, char stringQuote,
                 boolean asciiWhitespaceAfterBang) {
        this(type, lexeme, line, column, stringQuote, asciiWhitespaceAfterBang, lexeme.length());
    }

    // Synthetic tokens have no provenance for immediate source trivia.
    public Token(Type type, String lexeme, int line, int column, char stringQuote) {
        this(type, lexeme, line, column, stringQuote, false);
    }

    public Token(Type type, String lexeme, int line, int column) {
        this(type, lexeme, line, column, '\0');
    }
    public enum Type {
        IDENT,
        INT,
        FLOAT,
        IMAG,
        STRING,
        TEMPLATE_LITERAL,
        SYMBOL_LITERAL,

        DEFINE, CLASS, ENUM, MODULE, CONTRACT, CONFORMS, NAMESPACE, IMPORT, EXPORT, FROM, AS, EXTENDS, IMPLEMENTS,
        TRY, CATCH, FINALLY, END, FI, IF, IFNOT, UNLESS, GUARD, DO, ELSE, THEN,
        NEW, SPAWN, STOP, DONE, GPU, QUANTUM, AWAIT, RT, ASYNC, SUSPENDS, GENERATOR, NLEX, TRAP, NB, CB, SELECT, READCH, WRITECH, ACTOR, ISOACTOR, SHARED, DEF, FNC, ROUTINE, WHILE, FOR, OF, LOOP, BLOCK, BREAK, CONTINUE, YIELD, SUPER, ELSEIF, SWITCH, OVER, MATCH, MATCHES, EQ, NEQ, IS, WHEN, CASE, DEFAULT, FIRST, UNTRUSTED, TYPE, TYPEOF,
        INTERFACE, TRAIT, STRUCT, INFER, TYPES, IMPL, ABSTRACT, VOID, STATIC, PUB, PRIVATE, STRUCTURAL, RETURN, DEFER, UNSAFE, THROW, RAISE, PANIC, RECOVER,
        VAL, CONST, LET, MUT, SELF, TRUE, FALSE, NULL, OBJ, ARR,
        CPU,

        LPAREN, RPAREN, LBRACE, RBRACE, LBRACKET, RBRACKET,
        COMMA, DOT, RANGE_DOTS, ELLIPSIS, SEMICOLON, COLON, DOUBLE_COLON, COLON_ASSIGN, QUESTION, FALLIBLE_BIND, AT, BACKTICK,
        PLUS, MINUS, STAR, SLASH, PERCENT, PIPE, PIPE_FORWARD, PIPE_REVERSE, AMP, CARET, TILDE, BANG, UNICODE_NOT,
        EQUAL, EQUAL_EQUAL, BANG_EQUAL,
        LT, LTE, GT, GTE,
        ARROW, FAT_ARROW, BULLET,
        /** `$`: an explicit-invocation placeholder argument (atto-spec explicit-invocation-v1). */
        DOLLAR,
        /** `#![`, which opens an inner attribute (atto-spec unified-annotations-attributes-v1). */
        INNER_ATTRIBUTE_OPEN,
        EOF
    }
}

