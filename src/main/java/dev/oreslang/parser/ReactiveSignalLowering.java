package dev.oreslang.parser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.oreslang.parser.Token.Type.*;

/**
 * Extract the closed graph of a standalone signal main. Only generated scalar
 * locals, checked guest expressions and branches reach the ordinary parser.
 * No host callbacks, source fragments, payload references or handles escape.
 * Keep admission in sync with atto-platform-conformance/tools/reactive_signals.py.
 */
final class ReactiveSignalLowering {
    private enum Kind { Signal, ReadSignal, WriteSignal, Computed, Effect, ReactiveScope }
    private record Binding(int slot, Kind kind, String type, long owners) {
        boolean readable() {
            return kind == Kind.Signal || kind == Kind.ReadSignal || kind == Kind.Computed;
        }
        boolean writable() { return kind == Kind.Signal || kind == Kind.WriteSignal; }
        String annotation() { return type == null ? kind.name() : kind.name() + "<" + type + ">"; }
    }
    private record Formula(int dest, String op, int input, int yes, int no, long literal) {
        long sources() { return bit(input) | bit(yes) | bit(no); }
    }
    private record Observer(int handle, int source, int sink, long owners) {}
    private static long bit(int n) { return 1L << n; }
    private static String value(int n) { return "rxv" + n; }
    private final List<Token> tokens;
    private final String source;
    private final Map<String, Binding> names = new HashMap<>();
    private final Map<String, Integer> strings = new HashMap<>();
    private final List<Formula> formulas = new ArrayList<>();
    private final List<Observer> observers = new ArrayList<>();
    private final StringBuilder out = new StringBuilder("pub fnc main(): int {\n");
    private long inputs, sinks, dirty, pending, closed, flags;
    private int pos, statements;

    private ReactiveSignalLowering(String source, List<Token> tokens) {
        this.source = source;
        this.tokens = tokens;
    }

    static List<Token> scan(String source, Set<Token> gaps) {
        List<Token> tokens = new Lexer(source).scanWithLabelGaps(gaps);
        // Preserve ordinary declarations, imports, user-defined generic functions
        // and strings/comments which happen to mention Signal.
        if (tokens.size() < 12 || tokens.get(0).type() != PUB || tokens.get(1).type() != FNC
                || !tokens.get(2).lexeme().equals("main") || tokens.get(7).type() != LBRACE)
            return tokens;
        boolean signal = false;
        int braces = 0;
        for (int i = 7; i < tokens.size(); i++) {
            var t = tokens.get(i);
            if (t.type() == LBRACE) braces++;
            if (t.type() == RBRACE && --braces == 0 && i != tokens.size() - 2) return tokens;
            if (t.type() == IDENT && t.lexeme().equals("Signal") && tokens.get(i-1).type() == EQUAL
                    && tokens.get(i+1).type() == LT) signal = true;
        }
        if (!signal) return tokens;
        if (tokens.size() > 2048 || source.getBytes(StandardCharsets.UTF_8).length > 65536)
            throw new IllegalArgumentException("E_REACTIVE_INT: input limit");
        return new ReactiveSignalLowering(source, tokens).lower();
    }

    private IllegalArgumentException error(String why) {
        Token t = tokens.get(Math.min(pos, tokens.size()-1));
        return new IllegalArgumentException("E_REACTIVE_INT at " + t.line() + ":" + t.column() + ": " + why);
    }
    private Token peek() {
        if (pos >= tokens.size()) throw error("unexpected end");
        return tokens.get(pos);
    }
    private boolean at(String s) {
        var t = peek();
        return t.type() != STRING && t.type() != TEMPLATE_LITERAL && t.type() != SYMBOL_LITERAL
                && t.lexeme().equals(s);
    }
    private void take(String... words) {
        for (String s : words) {
            if (!at(s)) throw error("expected " + s);
            pos++;
        }
    }
    private static final Set<String> RESERVED = Set.of("main", "int", "bool", "mut", "task", "else",
            "loop", "susp", "as", "from", "static", "end", "rt", "unsafe", "new", "break", "continue");
    private String name() {
        var t = peek();
        if (t.type() != IDENT || !t.lexeme().matches("[a-z][a-z0-9_]{0,127}")
                || RESERVED.contains(t.lexeme()))
            throw error("invalid local");
        pos++;
        return t.lexeme();
    }
    private Binding lookup() {
        Binding b = names.get(name());
        if (b == null) throw error("unknown binding");
        return b;
    }
    private String payload() {
        take("<");
        if (!at("int") && !at("bool") && !at("string")) throw error("unsupported payload");
        String t = tokens.get(pos++).lexeme();
        take(">");
        return t;
    }
    private long number() {
        Token t = peek();
        if (t.type() != INT || t.lexeme().length() > 64 || !t.lexeme().matches("[0-9](_?[0-9])*"))
            throw error("expected decimal integer");
        try {
            long n = Long.parseLong(t.lexeme().replace("_", ""));
            pos++;
            return n;
        } catch (NumberFormatException e) { throw error("integer overflow"); }
    }
    private int text() {
        Token t = peek();
        if (t.type() != STRING || (t.stringQuote() != '"' && t.stringQuote() != '\'')
                || t.lexeme().getBytes(StandardCharsets.UTF_8).length > 4096)
            throw error("expected bounded text literal");
        // The general lexer also accepts legacy escapes. Check the original span.
        int start = 0;
        for (int line = 1; line < t.line(); line++) {
            while (start < source.length() && source.charAt(start) != '\n' && source.charAt(start) != '\r') start++;
            if (start >= source.length()) throw error("bad string position");
            if (source.charAt(start++) == '\r' && start < source.length() && source.charAt(start) == '\n') start++;
        }
        int i = start + t.column() - 1;
        if (i >= source.length() || source.charAt(i++) != t.stringQuote()) throw error("unsupported quote");
        while (i < source.length() && source.charAt(i) != t.stringQuote()) {
            char c = source.charAt(i++);
            if (c == '\n' || c == '\r') throw error("newline in text");
            if (c == '\\' && (i == source.length() || "nrt\"'\\".indexOf(source.charAt(i++)) < 0))
                throw error("unsupported escape");
        }
        if (i == source.length()) throw error("unterminated text");
        pos++;
        // Literal-only profile. Exact decoded equality is the sole text operation.
        return strings.computeIfAbsent(t.lexeme(), ignored -> strings.size());
    }
    private long literal(String type) {
        if (type.equals("int")) return number();
        if (type.equals("string")) return text();
        if (at("true")) { pos++; return 1; }
        take("false");
        return 0;
    }
    private void emit(String code) {
        if (++statements > 4096 || out.length() + code.length() > 65536)
            throw error("graph expansion limit");
        out.append(code).append('\n');
    }
    private void cell(int n, long initial) { emit("let int " + value(n) + " = " + initial + ";"); }
    private void assign(int n, String expr) { emit("set " + value(n) + " <- " + expr + ";"); }
    private void when(int n, boolean enabled) { emit("if " + value(n) + " eq " + (enabled ? 1 : 0) + " do"); }

    private int read(String type) {
        Binding b = lookup();
        if (!b.readable() || !type.equals(b.type)) throw error("invalid read");
        take(".", "get", "(", ")");
        return b.slot;
    }
    private Formula formula(int dest, String type) {
        if (type.equals("string")) throw error("unsupported computed text");
        take("(", "|", "|", "->");
        if (type.equals("int") && at("{")) {
            take("{", "if");
            int flag = read("bool");
            take("then", "return");
            int yes = read("int");
            take(";", "fi", "return");
            int no = read("int");
            take(";", "}");
            return new Formula(dest, "choose", flag, yes, no, 0);
        }
        Binding src = lookup();
        if (!src.readable()) throw error("read denied");
        int a = src.slot;
        take(".");
        boolean scoped = at("with_read");
        if ((scoped || type.equals("bool")) && src.kind == Kind.Computed)
            throw error("expected raw signal");
        if (scoped) {
            take("with_read", "(", "|");
            String arg = name();
            take("|", "->", arg);
        } else take("get", "(", ")");
        Formula result;
        if (type.equals("bool")) {
            take("eq");
            result = new Formula(dest, "eq", a, a, a, literal(src.type));
        } else {
            if (!src.type.equals("int")) throw error("expected integer");
            if (at("*") || (scoped && at("+"))) {
                String op = tokens.get(pos++).lexeme();
                result = new Formula(dest, op, a, a, a, number());
            } else {
                take("+");
                int b = read("int");
                result = new Formula(dest, "sum", a, b, b, 0);
            }
        }
        if (scoped) take(")");
        return result;
    }

    private Binding declare(int slot) {
        String ctor = peek().lexeme();
        long owners = 0;
        Binding receiver = names.get(ctor);
        if (receiver != null && receiver.kind == Kind.ReactiveScope && peek().type() == IDENT) {
            owners = receiver.owners;
            if ((closed & owners) != 0) throw error("disposed scope");
            take(ctor, ".");
            if (at("effect")) { take("effect"); ctor = "Effect"; }
            else { take("child"); ctor = "ReactiveScope"; }
        } else if (at("Signal") || at("Computed") || at("ReactiveScope") || at("Effect")) {
            take(ctor);
        } else {
            Binding b = lookup();
            if (b.kind != Kind.Signal) throw error("cannot upgrade a view");
            take(".");
            boolean reader = at("read_only");
            take(reader ? "read_only" : "write_only", "(");
            return new Binding(b.slot, reader ? Kind.ReadSignal : Kind.WriteSignal, b.type, 0);
        }
        if (ctor.equals("ReactiveScope")) {
            take("(");
            return new Binding(slot, Kind.ReactiveScope, null, owners | bit(slot));
        }
        if (ctor.equals("Effect")) {
            take("(", "|", "|", "->", "{");
            Binding dest = lookup();
            take(".", "set", "(");
            Binding src = lookup();
            take(".", "get", "(", ")", ")", ";", "}");
            if (!dest.writable() || src.kind != Kind.Computed || !dest.type.equals(src.type)
                    || ((inputs | sinks) & bit(dest.slot)) != 0) throw error("invalid sink or feedback");
            sinks |= bit(dest.slot);
            pending &= ~bit(src.slot);
            refresh(bit(src.slot));
            assign(dest.slot, value(src.slot));
            emit("let int rxprev" + slot + " = " + value(src.slot) + ";");
            observers.add(new Observer(slot, src.slot, dest.slot, owners));
            return new Binding(slot, Kind.Effect, null, owners);
        }
        String type = payload();
        if (ctor.equals("Signal")) {
            take("(");
            cell(slot, literal(type));
            return new Binding(slot, Kind.Signal, type, 0);
        }
        if (sinks != 0) throw error("computed after effect");
        Formula f = formula(slot, type);
        cell(slot, 0);
        formulas.add(f);
        inputs |= f.sources();
        pending = (pending & ~f.sources()) | bit(slot);
        dirty |= bit(slot);
        return new Binding(slot, Kind.Computed, type, 0);
    }

    private void declaration() {
        take("const");
        String key = name();
        if (names.size() >= 64 || names.containsKey(key)) throw error("too many or duplicate locals");
        String annotation = null;
        if (at(":")) {
            take(":");
            if (peek().type() != IDENT) throw error("expected capability type");
            annotation = tokens.get(pos++).lexeme();
            if (!annotation.equals("ReactiveScope") && !annotation.equals("Effect"))
                annotation += "<" + payload() + ">";
        }
        take("=");
        Binding b = declare(names.size());
        take(")", ";");
        if (annotation != null && !annotation.equals(b.annotation())) throw error("capability or type mismatch");
        names.put(key, b);
    }

    private void statement(int depth) {
        if (at("batch") && tokens.get(pos+1).type() == LPAREN) {
            if (depth == 32) throw error("batch depth");
            take("batch", "(", "|", "|", "->", "{");
            while (!at("}")) statement(depth+1);
            take("}", ")", ";");
            if (depth == 0) flush();
            return;
        }
        if (pending != 0) throw error("mutation before observation");
        Binding b = lookup();
        take(".");
        if (b.kind == Kind.Effect || b.kind == Kind.ReactiveScope) {
            take("dispose", "(", ")", ";");
            if (b.kind == Kind.ReactiveScope) closed |= bit(b.slot);
            observers.removeIf(e -> e.handle == b.slot || (e.owners & closed) != 0);
            return;
        }
        if (!b.writable()) throw error("write denied");
        if (at("set")) {
            take("set", "(");
            assign(b.slot, Long.toString(literal(b.type)));
        } else {
            if (!b.readable() || !b.type.equals("int")) throw error("update denied");
            take("update", "(", "|");
            String arg = name();
            take("|", "->", arg, "+");
            assign(b.slot, value(b.slot) + " + " + number());
        }
        take(")", ";");
        long changed = bit(b.slot);
        for (Formula f : formulas) {
            if ((changed & f.sources()) != 0) {
                changed |= bit(f.dest);
                dirty |= bit(f.dest);
            }
        }
        if (depth == 0) flush();
    }

    private void flush() {
        long changed = 0;
        for (Observer e : observers) changed |= bit(e.source) & dirty;
        if (changed == 0) return;
        refresh(changed);
        for (Observer e : observers) {
            if ((changed & bit(e.source)) == 0) continue;
            String previous = "rxprev" + e.handle;
            emit("if " + previous + " neq " + value(e.source) + " do");
            assign(e.sink, value(e.source));
            emit("set " + previous + " <- " + value(e.source) + ";");
            emit("fi");
        }
    }

    private void evaluate(Formula f) {
        String a = value(f.input);
        switch (f.op) {
            case "choose" -> {
                when(f.input, true);
                assign(f.dest, value(f.yes));
                emit("else");
                assign(f.dest, value(f.no));
                emit("fi");
            }
            case "eq" -> {
                emit("if " + a + " eq " + f.literal + " do");
                assign(f.dest, "1");
                emit("else");
                assign(f.dest, "0");
                emit("fi");
            }
            case "sum" -> assign(f.dest, a + " + " + value(f.yes));
            case "+", "*" -> assign(f.dest, a + " " + f.op + " " + f.literal);
            default -> throw error("invalid computation");
        }
    }

    // Propagate demand backwards. Evaluate once in declaration order. Conditional
    // nodes stay dirty until unconditionally demanded, even across later writes.
    private void refresh(long needed) {
        long certain = needed;
        for (int i = formulas.size()-1; i >= 0; i--) {
            Formula f = formulas.get(i);
            if ((needed & dirty & bit(f.dest)) == 0) continue;
            needed |= f.sources();
            if ((certain & bit(f.dest)) != 0)
                certain |= f.op.equals("choose") ? bit(f.input) : f.sources();
        }
        // Total predicates only read raw cells. Selection needs them before arithmetic.
        for (Formula f : formulas) {
            if (f.op.equals("eq") && (needed & dirty & bit(f.dest)) != 0) {
                evaluate(f);
                dirty &= ~bit(f.dest);
            }
        }
        long conditional = needed & dirty & ~certain;
        for (long bits = conditional; bits != 0; bits &= bits - 1) {
            int n = Long.numberOfTrailingZeros(bits);
            if ((flags & bit(n)) == 0) cell(64+n, 0);
            else assign(64+n, "0");
            flags |= bit(n);
        }
        for (int i = formulas.size()-1; i >= 0; i--) {
            Formula f = formulas.get(i);
            long deps = f.sources() & conditional;
            if ((needed & dirty & bit(f.dest)) == 0 || deps == 0) continue;
            boolean guarded = (conditional & bit(f.dest)) != 0;
            if (guarded) when(64+f.dest, true);
            if (f.op.equals("choose")) {
                for (boolean yes : new boolean[]{true, false}) {
                    int arm = yes ? f.yes : f.no;
                    if ((deps & bit(arm)) != 0) {
                        when(f.input, yes);
                        assign(64+arm, "1");
                        emit("fi");
                    }
                }
            } else {
                for (; deps != 0; deps &= deps - 1) assign(64+Long.numberOfTrailingZeros(deps), "1");
            }
            if (guarded) emit("fi");
        }
        for (Formula f : formulas) {
            if ((needed & dirty & bit(f.dest)) == 0) continue;
            boolean guarded = (conditional & bit(f.dest)) != 0;
            if (guarded) when(64+f.dest, true);
            evaluate(f);
            if (guarded) emit("fi");
            else dirty &= ~bit(f.dest);
        }
    }

    private List<Token> lower() {
        take("pub", "fnc", "main", "(", ")", ":", "int", "{");
        while (!at("return")) {
            if (at("const")) declaration();
            else statement(0);
        }
        take("return");
        int result = read("int");
        take(";", "}");
        if (peek().type() != EOF || pending != 0) throw error("expected end and observed leaves");
        refresh(bit(result));
        emit("return " + value(result) + ";\n}");
        return new Lexer(out.toString()).scan();
    }
}
