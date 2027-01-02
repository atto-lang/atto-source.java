package dev.oreslang.runtime;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

import static dev.oreslang.parser.Token.Type.*;

/**
 * Opt-in linker for one closed, declarative supervisor unit. No arbitrary
 * hook evaluation. The embedding host controls both the available linked
 * actors and the isolation policy. Parsing never starts or publishes a child.
 */
public final class DeclarativeSupervisor {
    private final List<Token> tokens;
    private int cursor;

    private DeclarativeSupervisor(String source) {
        if (source.isEmpty() || source.length() > 65536) {
            throw new IllegalArgumentException("expected 1..65536 source units");
        }
        tokens = new Lexer(source).scan();
    }

    /** Keys are permitted source actor type names. Each child is shared and has no init arguments. */
    public static SupervisorStrategy.SupervisorFactory<Object> link(
            String source, Map<String, ActorRuntime.ActorCodeExecutor> allowed,
            IsolatePolicy isolation, SupervisorStrategy.Children children) {
        return link(source, allowed, isolation, children, System::nanoTime);
    }

    static SupervisorStrategy.SupervisorFactory<Object> link(
            String source, Map<String, ActorRuntime.ActorCodeExecutor> allowed,
            IsolatePolicy isolation, SupervisorStrategy.Children children, LongSupplier clock) {
        return new DeclarativeSupervisor(Objects.requireNonNull(source))
                .declaration(Map.copyOf(allowed), isolation, children, clock);
    }

    private SupervisorStrategy.SupervisorFactory<Object> declaration(
            Map<String, ActorRuntime.ActorCodeExecutor> allowed, IsolatePolicy isolation,
            SupervisorStrategy.Children children, LongSupplier clock) {
        take(DEFINE);
        eat(PUB);
        word("supervisor");
        take(IDENT);
        take(AS);
        word("policy");
        take(LBRACE);
        SupervisorStrategy.Mode mode = null;
        int limit = -1;
        long millis = 0;
        var fields = new HashSet<String>();
        while (!eat(RBRACE)) {
            String key = take(IDENT).lexeme();
            if (!fields.add(key)) throw error("duplicate policy field " + key);
            take(COLON);
            switch (key) {
                case "strategy" -> mode = switch (symbol()) {
                    case "one_for_one" -> SupervisorStrategy.Mode.ONE_FOR_ONE;
                    case "one_for_all" -> SupervisorStrategy.Mode.ONE_FOR_ALL;
                    case "rest_for_one" -> SupervisorStrategy.Mode.REST_FOR_ONE;
                    default -> throw error("unknown strategy");
                };
                case "max_restarts" -> limit = (int) number(0, 4096);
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
        take(LBRACE);
        var specs = new ArrayList<SupervisorStrategy.ChildSpec<?>>();
        var names = new HashSet<String>();
        while (!eat(RBRACE)) {
            if (specs.size() >= DirectorInventory.MAX_CHILDREN) throw error("too many children");
            take(AWAIT);
            take(SELF);
            take(DOT);
            word("spawn_actor");
            take(LPAREN);
            String name = take(IDENT).lexeme();
            var executor = allowed.get(name);
            if (executor == null || !names.add(name)) throw error("unavailable or duplicate child " + name);
            take(LPAREN);
            take(RPAREN);
            take(COMMA);
            word("restart");
            if (!eat(COLON)) take(EQUAL);
            var restart = switch (symbol()) {
                case "permanent" -> SupervisorStrategy.Restart.PERMANENT;
                case "transient" -> SupervisorStrategy.Restart.TRANSIENT;
                case "temporary" -> SupervisorStrategy.Restart.TEMPORARY;
                default -> throw error("unknown restart mode");
            };
            take(RPAREN);
            take(SEMICOLON);
            specs.add(SupervisorStrategy.ChildSpec.source(name, ActorRuntime.ActorKind.SHARED,
                    isolation, restart, executor, name));
        }
        take(END);
        take(EOF);
        return SupervisorStrategy.supervisor(mode, limit, Duration.ofMillis(millis), specs, clock, children);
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
