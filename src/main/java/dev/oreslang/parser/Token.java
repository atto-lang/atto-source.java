package dev.oreslang.parser;

public record Token(Type type, String lexeme, int line, int column, int utf16Offset) {
    /** Unknown source offset for synthetic or legacy tokens. */
    public static final int UNKNOWN_OFFSET = -1;

    public Token(Type type, String lexeme, int line, int column) {
        this(type, lexeme, line, column, UNKNOWN_OFFSET);
    }

    public Token {
        if (utf16Offset < UNKNOWN_OFFSET) throw new IllegalArgumentException("invalid token source offset");
    }

    public enum Type {
        IDENT,
        INT,
        FLOAT,
        IMAG,
        STRING,
        TEMPLATE_LITERAL,
        SYMBOL_LITERAL,

        DEFINE, MACRO, CLASS, MODULE, CONTRACT, CONFORMS, NAMESPACE, IMPORT, FROM, AS, EXTENDS, IMPLEMENTS,
        TRY, CATCH, FINALLY, END, FI, IF, GUARD, DO, ELSE, THEN,
        NEW, SPAWN, STOP, DONE, GPU, QUANTUM, AWAIT, RT, ASYNC, SUSPENDS, GENERATOR, NLEX, TRAP, NB, CB, SELECT, READCH, WRITECH, ACTOR, ISOACTOR, SHARED, DEF, FNC, ROUTINE, WHILE, FOR, OF, LOOP, BLOCK, BREAK, CONTINUE, YIELD, SUPER, ELSEIF, SWITCH, OVER, MATCH, MATCHES, EQ, NEQ, IS, WHEN, CASE, DEFAULT, FIRST, UNTRUSTED, TYPE, TYPEOF,
        INTERFACE, TRAIT, STRUCT, INFER, TYPES, IMPL, ABSTRACT, VOID, STATIC, PUB, PRIVATE, STRUCTURAL, RETURN, DEFER, UNSAFE, THROW, RAISE, PANIC, RECOVER,
        VAL, CONST, LET, MUT, SELF, TRUE, FALSE, NULL, OBJ, ARR,
        CPU,

        LPAREN, RPAREN, LBRACE, RBRACE, LBRACKET, RBRACKET,
        COMMA, DOT, ELLIPSIS, SEMICOLON, COLON, DOUBLE_COLON, QUESTION, AT, BACKTICK,
        PLUS, MINUS, STAR, SLASH, PERCENT, PIPE, PIPE_FORWARD, AMP, CARET, TILDE, BANG,
        EQUAL, EQUAL_EQUAL, BANG_EQUAL,
        LT, LTE, GT, GTE,
        ARROW, FAT_ARROW,
        EOF
    }
}

