package dev.oreslang.parser;

import java.util.List;
import java.util.Set;
import static dev.oreslang.parser.Token.Type.*;

/** One syntax-only statement. This API never creates an executable actor. */
public final class ActorLifecyclePreview {
    public record Syntax(String binding, String operation, String operand, String destination) {}
    private static final Set<String> OPS = Set.of("checkpoint", "fork", "migrate",
            "hibernate", "restore", "suspend", "resume", "terminate");
    private final List<Token> tokens;
    private int cursor;

    private ActorLifecyclePreview(String source) {
        tokens = new Lexer(source).scan();
    }

    private Token take(Token.Type type) {
        Token t = tokens.get(cursor++);
        if (t.type() != type) {
            throw new IllegalArgumentException("E_SYNTAX: expected " + type + " at "
                    + t.line() + ":" + t.column());
        }
        return t;
    }

    public static Syntax parse(String source) {
        return new ActorLifecyclePreview(source).statement();
    }

    private Syntax statement() {
        String binding = null;
        if (tokens.getFirst().type() == CONST) {
            take(CONST);
            binding = take(IDENT).lexeme();
            take(EQUAL);
        }
        Token op = take(IDENT);
        String operation = op.lexeme();
        boolean capture = operation.equals("checkpoint") || operation.equals("fork");
        if (!OPS.contains(operation) || capture != (binding != null)) {
            throw new IllegalArgumentException("E_SYNTAX: invalid lifecycle operation or binding");
        }
        Token bang = take(BANG);
        if (op.line() != bang.line() || op.column() + operation.length() != bang.column()) {
            throw new IllegalArgumentException("E_BANG_KEYWORD_WHITESPACE: attach ! to operation");
        }
        boolean target = !operation.equals("fork") && !operation.equals("restore");
        String operand = target && tokens.get(cursor).type() == ACTOR
                ? take(ACTOR).lexeme() : take(IDENT).lexeme();
        String destination = null;
        if (operation.equals("migrate")) {
            take(COMMA);
            destination = take(IDENT).lexeme();
        }
        take(SEMICOLON);
        take(EOF);
        return new Syntax(binding, operation, operand, destination);
    }
}
