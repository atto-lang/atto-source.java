package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.Ast.PanicDecision;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static dev.oreslang.parser.Token.Type.*;

/** Shared grammar for ordinary declarations and standalone supervisor plans. */
public final class SupervisorParser {
    private final List<Token> tokens;
    private int cursor;

    public SupervisorParser(List<Token> tokens, int cursor) {
        this.tokens = tokens;
        this.cursor = cursor;
    }

    int position() { return cursor; }
    public boolean atEnd() { return tokens.get(cursor).type() == EOF; }

    public Ast.SupervisorDecl declaration() {
        take(DEFINE);
        eat(PUB);
        return afterDefine();
    }

    Ast.SupervisorDecl afterDefine() {
        word("supervisor");
        String supervisor = take(IDENT).lexeme();
        take(AS);
        word("policy");
        take(LBRACE);
        Ast.RestartStrategy mode = null;
        int limit = -1;
        long millis = 0;
        Ast.RetryPolicy backoff = null;
        Ast.ShutdownPolicy shutdown = null;
        var fields = new HashSet<String>();
        while (!eat(RBRACE)) {
            String key = take(IDENT).lexeme();
            if (!fields.add(key)) throw error("duplicate policy field " + key);
            take(COLON);
            switch (key) {
                case "strategy" -> mode = switch (symbol()) {
                    case "one_for_one" -> Ast.RestartStrategy.ONE_FOR_ONE;
                    case "one_for_all" -> Ast.RestartStrategy.ONE_FOR_ALL;
                    case "rest_for_one" -> Ast.RestartStrategy.REST_FOR_ONE;
                    default -> throw error("unknown strategy");
                };
                case "max_restarts" -> limit = (int) number(0, 4096);
                case "backoff" -> backoff = backoff();
                case "shutdown" -> shutdown = shutdown();
                case "within_ms" -> millis = number(1, Long.MAX_VALUE / 1_000_000L);
                default -> throw error("unknown policy field " + key);
            }
            if (!eat(COMMA)) {
                take(RBRACE);
                break;
            }
        }
        if (mode == null || limit < 0 || millis == 0) throw error("incomplete policy");

        take(ASYNC);
        word("on_start");
        take(LPAREN);
        take(RPAREN);
        if (!eat(ARROW)) take(COLON);
        take(VOID);
        Token.Type close = body();
        var specs = new ArrayList<Ast.SupervisedChild>();
        var names = new HashSet<String>();
        while (!eat(close)) {
            if (specs.size() >= 256) throw error("too many children");
            take(AWAIT);
            take(SELF);
            take(DOT);
            boolean nested = tokens.get(cursor).lexeme().equals("spawn_supervisor");
            word(nested ? "spawn_supervisor" : "spawn_actor");
            take(LPAREN);
            String name = take(IDENT).lexeme();
            if (!names.add(name)) throw error("duplicate child " + name);
            take(LPAREN);
            var arguments = new ArrayList<Object>();
            if (!eat(RPAREN)) {
                if (nested) throw error("nested supervisors take no arguments");
                do {
                    if (arguments.size() == 64) throw error("too many startup arguments");
                    if (eat(TRUE)) { arguments.add(true); continue; }
                    if (eat(FALSE)) { arguments.add(false); continue; }
                    if (tokens.get(cursor).type() == STRING) {
                        String text = take(STRING).lexeme();
                        if (text.length() > 65536) throw error("startup string too long");
                        arguments.add(text);
                        continue;
                    }
                    boolean negative = eat(MINUS);
                    String literal = take(INT).lexeme();
                    try { arguments.add(Long.parseLong(negative ? "-" + literal : literal)); }
                    catch (NumberFormatException invalid) { throw error("expected signed decimal int"); }
                } while (eat(COMMA));
                take(RPAREN);
            }
            take(COMMA);
            word("restart");
            if (!eat(COLON)) take(EQUAL);
            var restart = switch (symbol()) {
                case "permanent" -> Ast.ChildRestart.PERMANENT;
                case "transient" -> Ast.ChildRestart.TRANSIENT;
                case "temporary" -> Ast.ChildRestart.TEMPORARY;
                default -> throw error("unknown restart mode");
            };
            take(RPAREN);
            if (close == RBRACE) take(SEMICOLON);
            else eat(SEMICOLON);
            specs.add(new Ast.SupervisedChild(name, nested, restart, arguments));
        }
        if (specs.isEmpty()) throw error("expected at least one child");
        PanicDecision failure = PanicDecision.DEFAULT;
        PanicDecision quota = PanicDecision.DEFAULT;
        if (tokens.get(cursor).lexeme().equals("on_panic")) {
            word("on_panic");
            take(LPAREN);
            word("ActorFailure");
            String binder = take(IDENT).lexeme();
            take(RPAREN);
            if (!eat(ARROW)) take(COLON);
            word("Decision");
            close = body();
            String condition = null;
            PanicDecision selected = null;
            if (eat(IF)) {
                take(LPAREN);
                word(binder);
                take(DOT);
                word("kind");
                take(EQUAL_EQUAL);
                condition = symbol();
                if (!condition.equals("quota_exceeded") && !condition.equals("failure")) {
                    throw error("unsupported failure kind");
                }
                take(RPAREN);
                take(LBRACE);
                selected = decision(RBRACE);
                take(RBRACE);
            }
            PanicDecision fallback = decision(close);
            take(close);
            failure = "failure".equals(condition) ? selected : fallback;
            quota = "quota_exceeded".equals(condition) ? selected : fallback;
        }
        take(END);
        return new Ast.SupervisorDecl(supervisor, mode, limit, millis, List.copyOf(specs), failure, quota, backoff, shutdown);
    }

    private Ast.RetryPolicy backoff() {
        take(LBRACE);
        var fields = new HashSet<String>();
        long initial = 0, max = 0;
        int jitter = 0;
        do {
            String key = take(IDENT).lexeme();
            if (!fields.add(key)) throw error("duplicate backoff field " + key);
            take(COLON);
            switch (key) {
                case "initial_ms" -> initial = number(1, 86_400_000);
                case "max_ms" -> max = number(1, 86_400_000);
                case "jitter_pct" -> jitter = (int) number(0, 100);
                default -> throw error("unknown backoff field " + key);
            }
        } while (eat(COMMA) && tokens.get(cursor).type() != RBRACE);
        take(RBRACE);
        return new Ast.RetryPolicy(initial, max, jitter);
    }

    private Ast.ShutdownPolicy shutdown() {
        take(LBRACE);
        var fields = new HashSet<String>();
        boolean reverse = true, drain = true;
        long timeout = 0;
        do {
            String key = take(IDENT).lexeme();
            if (!fields.add(key)) throw error("duplicate shutdown field " + key);
            take(COLON);
            switch (key) {
                case "order" -> reverse = switch (symbol()) {
                    case "reverse" -> true;
                    case "forward" -> false;
                    default -> throw error("expected reverse or forward");
                };
                case "drain" -> {
                    drain = eat(TRUE);
                    if (!drain) take(FALSE);
                }
                case "timeout_ms" -> timeout = number(1, 86_400_000);
                default -> throw error("unknown shutdown field " + key);
            }
        } while (eat(COMMA) && tokens.get(cursor).type() != RBRACE);
        take(RBRACE);
        return new Ast.ShutdownPolicy(reverse, drain, timeout);
    }

    private Token.Type body() {
        if (eat(DOUBLE_COLON)) return END;
        take(LBRACE);
        return RBRACE;
    }

    private PanicDecision decision(Token.Type close) {
        take(RETURN);
        PanicDecision result = switch (symbol()) {
            case "default" -> PanicDecision.DEFAULT;
            case "stop" -> PanicDecision.STOP;
            case "escalate" -> PanicDecision.ESCALATE;
            default -> throw error("unknown panic decision");
        };
        if (close == RBRACE) take(SEMICOLON);
        else eat(SEMICOLON);
        return result;
    }

    private String symbol() {
        if (tokens.get(cursor).stringQuote() != 0) throw error("expected unquoted policy symbol");
        return take(SYMBOL_LITERAL).lexeme();
    }

    private long number(long min, long max) {
        Token token = take(INT);
        long n;
        try {
            n = Long.parseLong(token.lexeme());
        } catch (NumberFormatException invalid) {
            throw error("expected a decimal integer");
        }
        if (n < min || n > max) throw error("expected " + min + ".." + max);
        return n;
    }

    private void word(String expected) {
        if (!tokens.get(cursor).lexeme().equals(expected)) throw error("expected " + expected);
        take(IDENT);
    }

    private boolean eat(Token.Type type) {
        if (tokens.get(cursor).type() != type) return false;
        cursor++;
        return true;
    }

    private Token take(Token.Type type) {
        if (!eat(type)) throw error("expected " + type);
        return tokens.get(cursor - 1);
    }

    private IllegalArgumentException error(String message) {
        Token token = tokens.get(cursor);
        return new IllegalArgumentException("supervisor " + token.line() + ":" + token.column() + " " + message);
    }
}
