package dev.oreslang.runtime;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import dev.oreslang.runtime.SupervisorStrategy.Decision;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

import static dev.oreslang.parser.Token.Type.*;

/**
 * Compiler and host linker for a closed tree of declarative supervisors. No arbitrary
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

    private record Child(String name, boolean supervisor, SupervisorStrategy.Restart restart) { }
    private record Declaration(String name, SupervisorStrategy.Mode mode, int limit, long millis,
                               List<Child> children, Decision failure, Decision quota) { }

    /** Immutable source plan. Compilation needs no actor handles or runtime. */
    public static final class Program {
        private final Map<String, Declaration> declarations;
        private final String root;

        private Program(LinkedHashMap<String, Declaration> declarations) {
            this.declarations = Map.copyOf(declarations);
            Set<String> roots = new HashSet<>(declarations.keySet());
            for (var d : declarations.values()) {
                for (var c : d.children()) {
                    if (c.supervisor() && !roots.remove(c.name())) {
                        throw new IllegalArgumentException("missing or multiply owned supervisor " + c.name());
                    }
                    if (!c.supervisor() && declarations.containsKey(c.name())) {
                        throw new IllegalArgumentException("supervisor used as actor " + c.name());
                    }
                }
            }
            if (roots.size() != 1) throw new IllegalArgumentException("expected one supervisor root");
            root = roots.iterator().next();
            if (count(root, 1) != declarations.size()) throw new IllegalArgumentException("disconnected cycle");
        }

        private int count(String name, int depth) {
            if (depth > 32) throw new IllegalArgumentException("supervisor depth exceeds 32");
            int total = 1;
            for (var child : declarations.get(name).children()) {
                if (child.supervisor()) total += count(child.name(), depth + 1);
            }
            return total;
        }

        public String rootName() { return root; }

        public Set<String> requiredActors() {
            var names = new HashSet<String>();
            for (var declaration : declarations.values()) {
                for (var child : declaration.children()) {
                    if (!child.supervisor()) names.add(child.name());
                }
            }
            return Set.copyOf(names);
        }

        public Set<String> supervisorNames() { return declarations.keySet(); }

        /** Backoff belongs to the embedding host. Zero durations preserve immediate recovery. */
        public SupervisorStrategy.SupervisorFactory<Object> link(
                Map<String, ActorRuntime.ActorCodeExecutor> allowed, IsolatePolicy isolation,
                SupervisorStrategy.Children children, Duration base, Duration cap) {
            if (base.isNegative() || cap.compareTo(base) < 0 || cap.compareTo(Duration.ofDays(1)) > 0) {
                throw new IllegalArgumentException("expected 0 <= base <= cap <= 1 day");
            }
            return bind(root, Map.copyOf(allowed), isolation, children, System::nanoTime,
                    base.toNanos(), cap.toNanos());
        }

        private SupervisorStrategy.SupervisorFactory<Object> bind(
                String name, Map<String, ActorRuntime.ActorCodeExecutor> allowed, IsolatePolicy isolation,
                SupervisorStrategy.Children children, LongSupplier clock, long base, long cap) {
            var d = declarations.get(name);
            var specs = new ArrayList<SupervisorStrategy.ChildSpec<?>>();
            for (var c : d.children()) {
                if (c.supervisor()) {
                    var nested = bind(c.name(), allowed, isolation, new SupervisorStrategy.Children(), clock, base, cap);
                    specs.add(new SupervisorStrategy.ChildSpec<>(c.name(), ActorRuntime.ActorKind.SHARED,
                            isolation, c.restart(), nested));
                } else {
                    var executor = allowed.get(c.name());
                    if (executor == null) throw new IllegalArgumentException("unavailable child " + c.name());
                    specs.add(SupervisorStrategy.ChildSpec.source(c.name(), ActorRuntime.ActorKind.SHARED,
                            isolation, c.restart(), executor, c.name()));
                }
            }
            return SupervisorStrategy.declarative(d.mode(), d.limit(), Duration.ofMillis(d.millis()),
                    specs, clock, children, new SupervisorStrategy.Recovery(d.failure(), d.quota(), base, cap));
        }
    }

    public static Program compile(String source) {
        var parser = new DeclarativeSupervisor(Objects.requireNonNull(source));
        var declarations = new LinkedHashMap<String, Declaration>();
        while (!parser.eat(EOF)) {
            var d = parser.declaration();
            if (declarations.putIfAbsent(d.name(), d) != null) {
                throw new IllegalArgumentException("duplicate supervisor " + d.name());
            }
        }
        return new Program(declarations);
    }

    public static SupervisorStrategy.SupervisorFactory<Object> link(
            String source, Map<String, ActorRuntime.ActorCodeExecutor> allowed,
            IsolatePolicy isolation, SupervisorStrategy.Children children) {
        return compile(source).link(allowed, isolation, children, Duration.ZERO, Duration.ZERO);
    }

    static SupervisorStrategy.SupervisorFactory<Object> link(
            String source, Map<String, ActorRuntime.ActorCodeExecutor> allowed,
            IsolatePolicy isolation, SupervisorStrategy.Children children, LongSupplier clock) {
        var program = compile(source);
        return program.bind(program.root, Map.copyOf(allowed), isolation, children, clock, 0, 0);
    }

    private Declaration declaration() {
        take(DEFINE);
        eat(PUB);
        word("supervisor");
        String supervisor = take(IDENT).lexeme();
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
        Token.Type close = body();
        var specs = new ArrayList<Child>();
        var names = new HashSet<String>();
        while (!eat(close)) {
            if (specs.size() >= DirectorInventory.MAX_CHILDREN) throw error("too many children");
            take(AWAIT);
            take(SELF);
            take(DOT);
            boolean nested = tokens.get(cursor).lexeme().equals("spawn_supervisor");
            word(nested ? "spawn_supervisor" : "spawn_actor");
            take(LPAREN);
            String name = take(IDENT).lexeme();
            if (!names.add(name)) throw error("duplicate child " + name);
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
            if (close == RBRACE) take(SEMICOLON);
            else eat(SEMICOLON);
            specs.add(new Child(name, nested, restart));
        }
        if (specs.isEmpty()) throw error("expected at least one child");
        Decision failure = Decision.DEFAULT;
        Decision quota = Decision.DEFAULT;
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
            Decision selected = null;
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
            Decision fallback = decision(close);
            take(close);
            failure = "failure".equals(condition) ? selected : fallback;
            quota = "quota_exceeded".equals(condition) ? selected : fallback;
        }
        take(END);
        return new Declaration(supervisor, mode, limit, millis, List.copyOf(specs), failure, quota);
    }

    private Token.Type body() {
        if (eat(DOUBLE_COLON)) return END;
        take(LBRACE);
        return RBRACE;
    }

    private Decision decision(Token.Type close) {
        take(RETURN);
        Decision result = switch (symbol()) {
            case "default" -> Decision.DEFAULT;
            case "stop" -> Decision.STOP;
            case "escalate" -> Decision.ESCALATE;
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
