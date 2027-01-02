package dev.oreslang.compiler;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Port of select_arms_v1.rs (canonical source: atto-common-source, shared/select_arms_v1).
 * Same source in, same bytes out, rejections included.
 */
public final class SelectArmsV1 {
    /** A rejection: one line with a stable code and a position. */
    public static final class Rejection extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        Rejection(String code, String message, int line, int col) {
            super("E_SELECT_ARMS_" + code + ": " + message + " at " + line + ":" + col);
        }
    }

    private enum Ty { INT, BOOL }
    private enum Kind { WORD, INT, SYM, END }
    private enum Op { LIT, FLAG, LOCAL, INPUT, SELECTED, NEG, NOT, ARITH, COMPARE, AND, OR, IF }
    private enum Holds { VALUE, CHANNEL, FUTURE }

    private record Token(Kind kind, String text, int line, int col, boolean joined) { }
    /** {@code c} is the condition of IF. */
    private record Expr(Op op, String text, int id, Ty type, boolean flag, Expr a, Expr b, Expr c) { }
    private record Channel(Ty type, int capacity, ArrayDeque<Integer> queue) { }
    /** {@code limit} is how often the arm may win in one loop activation, {@code wins} its counter. */
    private record Arm(List<Integer> channels, int take, Expr body, int limit, int wins) { }
    private record Input(String name, Ty type) { }
    private record Received(int from, int id) { }
    private record Code(String text, Set<Integer> vars) { }
    private record Typed(Code code, Long known, Ty type) { }
    private record Policy(int group, int limit) { }
    /** One run of a loop. Names from {@code from} on belong to the current pass. */
    private record Activation(int from, Map<Integer, Integer> counters) { }
    private enum Exit { NONE, CONTINUE, BREAK }

    private static final class Site {
        final List<Arm> arms = new ArrayList<>();
        Ty type;
        Arm winner;
        List<Integer> taken;
        /** Always scans from the top. Otherwise the scan starts at {@code turn}. */
        boolean first;
        int turn;
        /** Arms before the default. */
        int live;
    }

    private static final class Slot {
        final Holds holds;
        int id;
        final Ty type;
        final int line;
        final int col;
        boolean used;
        /** How many loops surround the declaration. */
        int nest;
        /** True for {@code let}, which {@code set} may change. */
        boolean mutable;

        Slot(Holds holds, int id, Ty type, int line, int col) {
            this.holds = holds;
            this.id = id;
            this.type = type;
            this.line = line;
            this.col = col;
        }
    }

    private static final class Scope {
        final List<Input> inputs;
        final boolean partial;
        Set<Integer> proven = Set.of();

        Scope(List<Input> inputs, boolean partial) {
            this.inputs = inputs;
            this.partial = partial;
        }
    }

    private static final BigInteger MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger COUNT_LIMIT = BigInteger.valueOf(Integer.MAX_VALUE);
    private static final Set<String> WIDE = Set.of(">>", "<<", "->", "=>", "&&", "||", "==", "!=", "<=", ">=");
    private static final String[] COMPARISONS = {"==", "!=", "<=", ">=", "<", ">"};
    private static final Set<String> RESERVED = Set.of("pub", "susp", "suspends", "fnc", "int", "i64", "int64", "bool",
            "if", "then", "else", "fi", "true", "false", "val", "let", "const", "mut", "select", "await", "writech",
            "readch", "return", "nb", "try", "do", "Channel", "Future", "over", "end", "default",
            "loop", "while", "for", "break", "continue", "set");
    private static final Map<String, Long> UNITS = Map.of("ns", 1L, "us", 1_000L, "ms", 1_000_000L,
            "s", 1_000_000_000L, "m", 60_000_000_000L, "h", 3_600_000_000_000L);

    private final List<Token> tokens;
    private final Map<String, Slot> slots = new HashMap<>();
    private final List<Channel> channels = new ArrayList<>();
    private final List<Site> sites = new ArrayList<>();
    private final List<String> helpers = new ArrayList<>();
    private final StringBuilder body = new StringBuilder();
    private Scope scope;
    private int at;
    private int depth;
    private int operators;
    private int values;
    /** What each stored value computes, or null after an overflow. */
    private final List<Long> computed = new ArrayList<>();
    /** Declared names in order, so that a loop pass can drop its own. */
    private final List<String> names = new ArrayList<>();
    private final List<Integer> counters = new ArrayList<>();
    private final ArrayDeque<Activation> loops = new ArrayDeque<>();
    private int steps;
    /** Check only: no commits, writes or output. */
    private boolean dry;
    private boolean selects;
    /** Inside a guard, where a bare {@code >} closes the policy list. */
    private boolean angle;

    private SelectArmsV1(List<Token> tokens) {
        this.tokens = tokens;
    }

    /** Checks {@code source} and lowers it to scalar Atto, or throws {@link Rejection}. */
    public static String lower(String source) {
        return new SelectArmsV1(lex(source)).program();
    }

    private static boolean letter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean digit(char c) {
        return c >= '0' && c <= '9';
    }

    private static List<Token> lex(String source) {
        // One char per UTF-8 byte, so columns match the native ports.
        String b = new String(source.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        int size = b.length();
        if (size > 65536) throw new Rejection("LIMIT", "source exceeds 65536 bytes", 1, 1);
        List<Token> out = new ArrayList<>();
        int i = 0;
        int line = 1;
        int start = 0;
        int last = -1;
        while (i < size) {
            char c = b.charAt(i);
            int col = i - start + 1;
            if (c == '\n') {
                i++;
                line++;
                start = i;
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\r') {
                i++;
                continue;
            }
            if (b.startsWith("//", i)) {
                while (i < size && b.charAt(i) != '\n') i++;
                continue;
            }
            int from = i;
            Kind kind = Kind.SYM;
            if (letter(c)) {
                while (i < size && (letter(b.charAt(i)) || digit(b.charAt(i)))) i++;
                kind = Kind.WORD;
            } else if (digit(c)) {
                while (i < size && (digit(b.charAt(i)) || b.charAt(i) == '_')) i++;
                kind = Kind.INT;
            } else if (i + 1 < size && WIDE.contains(b.substring(i, i + 2))) {
                i += 2;
            } else if ("(){}<>,;:.=+-*!^".indexOf(c) >= 0) {
                i++;
            } else {
                throw new Rejection("SYNTAX", "unsupported character", line, col);
            }
            String text = b.substring(from, i);
            if (text.equals("and") || text.equals("or")) {
                kind = Kind.SYM;
                text = text.equals("and") ? "&&" : "||";
            }
            out.add(new Token(kind, text, line, col, from == last));
            last = i;
        }
        out.add(new Token(Kind.END, "", line, size - start + 1, false));
        return out;
    }

    private static Expr node(Op op, String text, Expr a, Expr b) {
        return new Expr(op, text, 0, Ty.INT, false, a, b, null);
    }

    private static Expr leaf(Op op, int id, Ty type, boolean flag) {
        return new Expr(op, "", id, type, flag, null, null, null);
    }

    private static Ty typeOf(Expr e) {
        return switch (e.op) {
            case LIT, NEG, ARITH -> Ty.INT;
            case LOCAL, INPUT -> e.type;
            case IF -> typeOf(e.a);
            default -> Ty.BOOL;
        };
    }

    private static Set<Integer> join(Set<Integer> a, Set<Integer> b) {
        Set<Integer> out = new TreeSet<>(a);
        out.addAll(b);
        return out;
    }

    /** Ordinals proven present when {@code e} evaluates to {@code value}. */
    private static Set<Integer> facts(Expr e, boolean value) {
        if (e.op == Op.SELECTED && value) return Set.of(e.id);
        if (e.op == Op.NOT) return facts(e.a, !value);
        if ((e.op == Op.AND && value) || (e.op == Op.OR && !value)) return join(facts(e.a, value), facts(e.b, value));
        return Set.of();
    }

    private Token token() {
        return tokens.get(at);
    }

    private boolean nextIs(int ahead, String text) {
        Token t = tokens.get(Math.min(at + ahead, tokens.size() - 1));
        return t.kind != Kind.END && t.kind != Kind.INT && t.text.equals(text);
    }

    private boolean is(String text) {
        return nextIs(0, text);
    }

    private boolean any(String... words) {
        for (String w : words) if (is(w)) return true;
        return false;
    }

    private boolean eat(String text) {
        boolean found = is(text);
        if (found) at++;
        return found;
    }

    private Rejection failAt(int where, String code, String message) {
        Token t = tokens.get(where);
        return new Rejection(code, message, t.line, t.col);
    }

    private Rejection fail(String code, String message) {
        return failAt(at, code, message);
    }

    /** Two symbols written without a space, such as {@code +=} or {@code ..}. */
    private boolean pair(String a, String b) {
        boolean found = is(a) && nextIs(1, b) && tokens.get(at + 1).joined;
        if (found) at += 2;
        return found;
    }

    private void need(String... words) {
        for (String w : words) if (!eat(w)) throw fail("SYNTAX", "expected " + w);
    }

    private String name() {
        Token t = token();
        if (t.kind != Kind.WORD || t.text.equals("_") || RESERVED.contains(t.text)) throw fail("SYNTAX", "expected a name");
        at++;
        return t.text;
    }

    private void enter() {
        if (++depth > 64) throw fail("LIMIT", "nesting exceeds 64");
    }

    private void operator() {
        if (++operators > 256) throw fail("LIMIT", "expression exceeds 256 operators");
        at++;
    }

    private BigInteger number(BigInteger max, String code) {
        if (token().kind != Kind.INT) throw fail("SYNTAX", "expected an integer literal");
        BigInteger n = BigInteger.ZERO;
        for (char c : token().text.toCharArray()) {
            if (c == '_') continue;
            n = n.multiply(BigInteger.TEN).add(BigInteger.valueOf(c - '0'));
            if (n.compareTo(max) > 0) throw fail(code, "integer out of range");
        }
        at++;
        return n;
    }

    private Ty tryType() {
        if (eat("int") || eat("i64") || eat("int64")) return Ty.INT;
        return eat("bool") ? Ty.BOOL : null;
    }

    private Ty scalarType() {
        Ty t = tryType();
        if (t == null) throw fail("TYPE", "expected int or bool");
        return t;
    }

    private Ty typeArgument() {
        need("<");
        Ty t = scalarType();
        need(">");
        return t;
    }

    private void expectType(int where, Ty got, Ty want) {
        if (got != want) {
            throw failAt(where, "TYPE", "expected " + (want == Ty.INT ? "int" : "bool") + ", got " + (got == Ty.INT ? "int" : "bool"));
        }
    }

    private Expr expr() {
        enter();
        Expr left = conjunction();
        while (is("||")) left = logic(left, false);
        depth--;
        return left;
    }

    private Expr conjunction() {
        Expr left = comparison();
        while (is("&&")) left = logic(left, true);
        return left;
    }

    private Expr logic(Expr left, boolean and) {
        int where = at;
        operator();
        expectType(where, typeOf(left), Ty.BOOL);
        // The right side runs only when the left side did not decide.
        Set<Integer> saved = assume(left, and);
        int start = at;
        Expr right = and ? comparison() : conjunction();
        restore(saved);
        expectType(start, typeOf(right), Ty.BOOL);
        return node(and ? Op.AND : Op.OR, "", left, right);
    }

    private Set<Integer> assume(Expr e, boolean value) {
        if (scope == null) return Set.of();
        Set<Integer> saved = scope.proven;
        scope.proven = join(saved, facts(e, value));
        return saved;
    }

    private void restore(Set<Integer> saved) {
        if (scope != null) scope.proven = saved;
    }

    private boolean relation(String op) {
        return is(op) && !(angle && op.equals(">"));
    }

    private Expr comparison() {
        int start = at;
        Expr left = sum();
        for (String op : COMPARISONS) {
            if (!relation(op)) continue;
            operator();
            int from = at;
            Expr right = sum();
            if (!op.equals("==") && !op.equals("!=")) expectType(start, typeOf(left), Ty.INT);
            expectType(from, typeOf(right), typeOf(left));
            if (Arrays.stream(COMPARISONS).anyMatch(this::relation)) throw fail("SYNTAX", "comparisons do not chain");
            return node(Op.COMPARE, op, left, right);
        }
        return left;
    }

    private Expr sum() {
        int start = at;
        Expr left = product();
        while (any("+", "-")) {
            String op = token().text;
            operator();
            left = arith(op, start, left, false);
        }
        return left;
    }

    private Expr product() {
        int start = at;
        Expr left = unary();
        while (is("*")) {
            operator();
            left = arith("*", start, left, true);
        }
        return left;
    }

    private Expr arith(String op, int start, Expr left, boolean tight) {
        int from = at;
        Expr right = tight ? unary() : product();
        expectType(start, typeOf(left), Ty.INT);
        expectType(from, typeOf(right), Ty.INT);
        return node(Op.ARITH, op, left, right);
    }

    private Expr unary() {
        enter();
        Expr e;
        if (eat("-")) {
            if (token().kind == Kind.INT) {
                BigInteger n = number(MAX.add(BigInteger.ONE), "TYPE");
                e = node(Op.LIT, n.negate().toString(), null, null);
            } else {
                int from = at;
                Expr a = unary();
                expectType(from, typeOf(a), Ty.INT);
                e = node(Op.NEG, "", a, null);
            }
        } else if (eat("!")) {
            int from = at;
            Expr a = unary();
            expectType(from, typeOf(a), Ty.BOOL);
            e = node(Op.NOT, "", a, null);
        } else {
            e = primary();
        }
        depth--;
        return e;
    }

    private int input(String name) {
        if (scope != null) {
            for (int i = 0; i < scope.inputs.size(); i++) if (scope.inputs.get(i).name.equals(name)) return i;
        }
        return -1;
    }

    private boolean unproven(int i) {
        return scope.partial && !scope.proven.contains(i);
    }

    private Expr primary() {
        if (token().kind == Kind.INT) return node(Op.LIT, number(MAX, "TYPE").toString(), null, null);
        if (eat("true")) return leaf(Op.FLAG, 0, Ty.BOOL, true);
        if (eat("false")) return leaf(Op.FLAG, 0, Ty.BOOL, false);
        if (eat("(")) {
            boolean outer = angle;
            angle = false;
            Expr e = expr();
            angle = outer;
            need(")");
            return e;
        }
        if (eat("if")) {
            Expr c = condition();
            need("then");
            Set<Integer> saved = assume(c, true);
            Expr a = expr();
            restore(saved);
            need("else");
            saved = assume(c, false);
            int from = at;
            Expr b = expr();
            restore(saved);
            expectType(from, typeOf(b), typeOf(a));
            need("fi");
            return new Expr(Op.IF, "", 0, Ty.INT, false, a, b, c);
        }
        if (any("await", "select", "readch")) {
            throw fail("UNSUPPORTED", "await, select and readch must be a whole initializer");
        }
        if (is("selected") && nextIs(1, "(")) {
            at += 2;
            int where = at;
            int i = input(name());
            need(")");
            if (i >= 0 && unproven(i)) return leaf(Op.SELECTED, i, Ty.BOOL, false);
            throw failAt(where, "UNPROVEN", "selected() needs an unresolved binding of this arm");
        }
        int where = at;
        String name = name();
        int i = input(name);
        if (i >= 0) {
            if (unproven(i)) {
                throw failAt(where, "UNPROVEN", name + " may be absent, guard it with selected(" + name + ")");
            }
            return leaf(Op.INPUT, i, scope.inputs.get(i).type, false);
        }
        Slot slot = known(where, name);
        if (slot.holds != Holds.VALUE) throw failAt(where, "TYPE", name + " is not an int or bool value");
        return leaf(Op.LOCAL, slot.id, slot.type, false);
    }

    private Slot known(int where, String name) {
        Slot slot = slots.get(name);
        if (slot == null) throw failAt(where, "SCOPE", "unknown name " + name);
        return slot;
    }

    private Expr condition() {
        int from = at;
        Expr e = expr();
        expectType(from, typeOf(e), Ty.BOOL);
        return e;
    }

    /** A {@code do if} on one line, which opens its body with {@code then}. */
    private boolean prefixed() {
        return is("do") && nextIs(1, "if") && token().line == tokens.get(at + 1).line;
    }
    /** Opens the body of an {@code if}. True for {@code do}, false for the older {@code then}. */
    private boolean opener(boolean prefixed) {
        if (prefixed) need("then");
        else if (eat("do")) return true;
        else if (!eat("then")) throw fail("SYNTAX", "expected do or then");
        return false;
    }
    /** The optional {@code do} of {@code else do}, which belongs to {@code if ... do} only. */
    private void elseDo(boolean marked) {
        if (!is("do") || prefixed()) return;
        if (!marked) throw fail("SYNTAX", "else do needs if ... do");
        if (token().line != tokens.get(at - 1).line) throw fail("SYNTAX", "do after else belongs on the same line");
        at++;
    }

    /** The last {@code ;} of a body, which is optional before {@code else}, {@code fi} or a closing brace. */
    private void lastSemicolon() {
        if (!any("else", "fi", "}")) need(";");
    }

    private void endIf() {
        need("fi");
        eat(";");
    }

    private Expr block() {
        enter();
        Expr e;
        if (eat("return") || eat("^")) {
            e = expr();
            lastSemicolon();
        } else if (is("if") || prefixed()) {
            boolean prefixed = eat("do");
            at++;
            Expr c = condition();
            boolean marked = opener(prefixed);
            Set<Integer> saved = assume(c, true);
            Expr a = block();
            restore(saved);
            boolean hasElse = eat("else");
            if (hasElse) elseDo(marked);
            else endIf();
            saved = assume(c, false);
            int from = at;
            Expr b = block();
            restore(saved);
            expectType(from, typeOf(b), typeOf(a));
            if (hasElse) endIf();
            e = new Expr(Op.IF, "", 0, Ty.INT, false, a, b, c);
        } else {
            throw fail("SYNTAX", "arm block must end every path with ^ value or return value");
        }
        depth--;
        return e;
    }

    private void duration() {
        int where = at;
        long n = number(MAX, "POLICY").longValueExact();
        Long scale = token().joined ? UNITS.get(token().text) : null;
        if (scale == null) throw failAt(where, "POLICY", "duration needs a unit: ns, us, ms, s, m or h");
        at++;
        if (n == 0 || n > Long.MAX_VALUE / scale) throw failAt(where, "POLICY", "duration out of range");
    }

    /**
     * {@code group} is -1 without a combination, otherwise the count to take; 0 means every input.
     * {@code limit} is how often the arm may win in one loop activation.
     */
    private Policy policies(boolean once) {
        int group = -1;
        int usual = once ? 1 : Integer.MAX_VALUE;
        if (!eat("<")) return new Policy(group, usual);
        int open = at;
        Map<String, Integer> seen = new HashMap<>();
        do {
            int where = at;
            String key = token().text;
            if (token().kind != Kind.WORD) throw fail("POLICY", "expected an arm policy");
            at++;
            boolean combination = Set.of("all", "any", "quorum").contains(key);
            if (seen.containsKey(key)) throw failAt(where, "POLICY", "duplicate policy " + key);
            if (combination && group >= 0) throw failAt(where, "POLICY", "use one of all, any or quorum");
            if ((key.equals("count") && !once) || (key.equals("limit") && once)) {
                throw failAt(where, "POLICY", "once takes count, other arms take limit");
            }
            if (!loops.isEmpty() && (key.equals("rl") || key.equals("cooldown"))) {
                throw failAt(where, "UNSUPPORTED", key + " in a loop depends on time, which this profile does not know");
            }
            int n = 0;
            if (Set.of("quorum", "limit", "count", "rl", "burst").contains(key)) {
                need("=");
                n = number(COUNT_LIMIT, "POLICY").intValueExact();
                if (n == 0) throw failAt(where, "POLICY", key + " must be positive");
            } else if (key.equals("per") || key.equals("cooldown")) {
                need("=");
                duration();
            } else if (key.equals("guard")) {
                need("=");
                n = guard();
            } else if (!combination) {
                throw failAt(where, "POLICY", "unknown policy " + key);
            }
            if (combination) group = key.equals("all") ? 0 : key.equals("any") ? 1 : n;
            seen.put(key, n);
        } while (eat(","));
        need(">");
        int rl = seen.getOrDefault("rl", 0);
        if (rl == 0 && (seen.containsKey("per") || seen.containsKey("burst"))) {
            throw failAt(open, "POLICY", "per and burst require rl");
        }
        if (seen.getOrDefault("burst", 0) > rl) throw failAt(open, "POLICY", "burst cannot exceed rl");
        if (seen.getOrDefault("guard", 1) == 0) return new Policy(group, 0);
        return new Policy(group, seen.getOrDefault("count", seen.getOrDefault("limit", usual)));
    }

    /** The value of a guard, read once when the select starts. */
    private int guard() {
        operators = 0;
        angle = true;
        int where = at;
        Expr e = expr();
        angle = false;
        if (typeOf(e) != Ty.BOOL) throw failAt(where, "TYPE", "a guard is a bool, and a comparison with > needs parentheses");
        return (int) decide(where, e, "guard is not known");
    }

    private int channel() {
        int where = at;
        String name = name();
        Slot slot = known(where, name);
        if (slot.holds != Holds.CHANNEL) throw failAt(where, "TYPE", name + " is not a Channel");
        return slot.id;
    }

    private Received receive(List<Input> inputs) {
        boolean legacy = eat("readch");
        if (any("await", "writech")) throw fail("UNSUPPORTED", "only channel receives are in this profile");
        int from = at;
        int id = channel();
        Ty type = channels.get(id).type;
        if (is("<<")) throw fail("UNSUPPORTED", "only channel receives are in this profile");
        need(legacy ? ":" : ">>");
        if (eat("_")) {
            inputs.add(new Input("", type));
            return new Received(from, id);
        }
        if (is("const") && !legacy) throw fail("SYNTAX", "a received value binds with val or let");
        boolean bound = eat("val") || eat("let") || (legacy && eat("const"));
        if (!bound && !legacy) throw fail("SYNTAX", "expected val, let or _");
        int typeAt = at;
        Ty declared = tryType();
        int nameAt = at;
        String name = name();
        if (declared == null && !legacy && eat(":")) {
            typeAt = at;
            declared = scalarType();
        }
        if (declared != null) expectType(typeAt, declared, type);
        if (slots.containsKey(name) || inputs.stream().anyMatch(x -> x.name.equals(name))) {
            throw failAt(nameAt, "SCOPE", name + " is already declared");
        }
        inputs.add(new Input(name, type));
        return new Received(from, id);
    }

    private Expr armBody(Scope inner) {
        if (is("=>")) throw fail("SYNTAX", "select arms use ->");
        need("->");
        scope = inner;
        operators = 0;
        boolean braced = eat("{");
        Expr result = braced ? block() : expr();
        scope = null;
        if (braced) need("}");
        return result;
    }

    private int select() {
        int start = at;
        need("select");
        if (any("(", "from", "live", "random")) {
            throw fail("UNSUPPORTED", "counted, random and dynamic selection are not in this profile");
        }
        Site site = new Site();
        if (is("<")) {
            if (nextIs(1, "void")) throw fail("UNSUPPORTED", "select<void> is not in this profile");
            site.type = typeArgument();
        }
        site.first = eat("first");
        if (!site.first) eat("fair");
        String close = eat("over") ? "end" : "}";
        if (close.equals("}")) need("{");
        boolean fallback = false;
        int endpoints = 0;
        while (!is(close)) {
            if (fallback) throw fail("SYNTAX", "default must be the last arm");
            int where = at;
            if (site.arms.size() >= 64) throw fail("LIMIT", "select exceeds 64 arms");
            List<Integer> sources = new ArrayList<>();
            List<Input> inputs = new ArrayList<>();
            int take = 0;
            int limit = Integer.MAX_VALUE;
            boolean partial = false;
            if (eat("default")) {
                eat(":");
                fallback = true;
            } else {
                boolean once = is("once");
                if (!any("case", "when", "upon", "ready", "once")) {
                    throw fail("SYNTAX", "expected case, when, upon, ready, once or default");
                }
                at++;
                Policy policy = policies(once);
                int group = policy.group;
                limit = policy.limit;
                if (group < 0 && is("(")) throw fail("GROUP", "a combination needs all, any or quorum=N");
                if (group >= 0) need("(");
                do {
                    Received got = receive(inputs);
                    if (sources.contains(got.id)) throw failAt(got.from, "GROUP", "a combination cannot repeat a channel");
                    sources.add(got.id);
                    endpoints++;
                    if (sources.size() > 16) throw failAt(got.from, "LIMIT", "combination exceeds 16 inputs");
                    if (endpoints > 256) throw failAt(got.from, "LIMIT", "select exceeds 256 inputs");
                } while (group >= 0 && eat(","));
                take = sources.size();
                if (group >= 0) {
                    need(")");
                    if (sources.size() < 2) throw failAt(where, "GROUP", "a combination needs at least two inputs");
                    if (group > sources.size()) throw failAt(where, "GROUP", "quorum exceeds the number of inputs");
                    if (group > 0) take = group;
                    partial = take < sources.size();
                }
            }
            Expr result = armBody(new Scope(inputs, partial));
            if (site.type != null) expectType(where, typeOf(result), site.type);
            else site.type = typeOf(result);
            site.arms.add(new Arm(sources, take, result, limit, counter(where)));
            boolean ended = tokens.get(at - 1).text.equals("}");
            if (!eat(";") && !eat(",") && !ended && !is(close)) throw fail("SYNTAX", "expected ; or , between arms");
        }
        at++;
        if (site.arms.isEmpty()) throw failAt(start, "SYNTAX", "select needs at least one arm");
        selects = true;
        site.turn = counter(start);
        site.live = site.arms.size() - (fallback ? 1 : 0);
        sites.add(site);
        commit(site);
        return sites.size() - 1;
    }

    /**
     * The commit counter of an arm, or the turn of a select. The nearest loop activation owns it,
     * so every pass through that loop shares it.
     */
    private int counter(int key) {
        int fresh = counters.size();
        Integer old = loops.isEmpty() ? null : loops.getLast().counters.putIfAbsent(key, fresh);
        if (old != null) return old;
        counters.add(0);
        return fresh;
    }

    /**
     * First arm, from this select's turn on, that is under its limit and can take all it needs.
     * A group takes its first ready inputs in source order, or nothing.
     */
    private void commit(Site site) {
        if (dry || site.winner != null) return;
        int turn = site.first ? 0 : counters.get(site.turn);
        for (int n = 0; n < site.arms.size(); n++) {
            int index = n < site.live ? (turn + n) % site.live : n;
            Arm arm = site.arms.get(index);
            if (counters.get(arm.wins) >= arm.limit) continue;
            int left = arm.take;
            boolean[] chosen = new boolean[arm.channels.size()];
            for (int k = 0; k < chosen.length; k++) {
                chosen[k] = left > 0 && !channels.get(arm.channels.get(k)).queue.isEmpty();
                if (chosen[k]) left--;
            }
            if (left > 0) continue;
            List<Integer> taken = new ArrayList<>();
            for (int k = 0; k < chosen.length; k++) {
                taken.add(chosen[k] ? channels.get(arm.channels.get(k)).queue.removeFirst() : null);
            }
            if (index < site.live) {
                counters.set(arm.wins, counters.get(arm.wins) + 1);
                counters.set(site.turn, index + 1);
            }
            site.winner = arm;
            site.taken = taken;
            return;
        }
    }

    private Code helper(String text, Set<Integer> vars) {
        if (helpers.size() >= 1024) throw fail("LIMIT", "lowering exceeds 1024 helpers");
        if (vars.size() > 8) throw fail("LIMIT", "conditional captures more than 8 values");
        String h = "h" + helpers.size();
        helpers.add("fnc " + h + "(" + list("int ", vars) + "): int {\n" + text + "}\n");
        return new Code(h + "(" + list("", vars) + ")", vars);
    }

    private static String list(String prefix, Set<Integer> vars) {
        return new TreeSet<>(vars).stream().map(v -> prefix + "s" + v).collect(Collectors.joining(", "));
    }

    private Code share(Code c) {
        return c.text.indexOf(' ') < 0 || c.text.charAt(0) == 'h' ? c : helper("  return " + c.text + ";\n", c.vars);
    }

    private Code branch(Code l, String op, Code r, Code yes, Code no) {
        return helper("  if " + l.text + " " + op + " " + r.text + " do return " + yes.text + "; fi\n  return "
                + no.text + ";\n", join(join(l.vars, r.vars), join(yes.vars, no.vars)));
    }

    private Code choose(Expr e, List<Integer> taken, Code yes, Code no) {
        switch (e.op) {
            case FLAG:
                return e.flag ? yes : no;
            case SELECTED:
                return taken.get(e.id) != null ? yes : no;
            case NOT:
                return choose(e.a, taken, no, yes);
            case AND: {
                Code other = share(no);
                Code inner = choose(e.b, taken, yes, other);
                return choose(e.a, taken, inner, other);
            }
            case OR: {
                Code then = share(yes);
                Code inner = choose(e.b, taken, then, no);
                return choose(e.a, taken, then, inner);
            }
            case IF: {
                Code y = share(yes);
                Code n = share(no);
                Code then = choose(e.a, taken, y, n);
                Code other = choose(e.b, taken, y, n);
                return choose(e.c, taken, then, other);
            }
            case COMPARE: {
                Code l = value(e.a, taken);
                Code r = value(e.b, taken);
                return switch (e.text) {
                    case "!=" -> branch(l, "==", r, no, yes);
                    case "<=" -> branch(l, ">", r, no, yes);
                    case ">=" -> branch(l, "<", r, no, yes);
                    default -> branch(l, e.text, r, yes, no);
                };
            }
            default:
                return branch(value(e, taken), "==", new Code("1", Set.of()), yes, no);
        }
    }

    /** The int literal for {@code n}. Negative literals are spelled as a subtraction. */
    private static String literal(long n) {
        if (n >= 0) return Long.toString(n);
        return n == Long.MIN_VALUE ? "(0 - 9223372036854775807 - 1)" : "(0 - " + -n + ")";
    }

    private static Code held(int id) {
        return new Code("s" + id, Set.of(id));
    }

    private Code value(Expr e, List<Integer> taken) {
        switch (e.op) {
            case LIT:
                return new Code(literal(Long.parseLong(e.text)), Set.of());
            case LOCAL:
                return held(e.id);
            case INPUT:
                return taken.get(e.id) == null ? new Code("0", Set.of()) : held(taken.get(e.id));
            case NEG: {
                Code a = value(e.a, taken);
                return new Code("(0 - " + a.text + ")", a.vars);
            }
            case ARITH: {
                Code a = value(e.a, taken);
                Code b = value(e.b, taken);
                // A left operand of the same precedence needs no parentheses of its own, so a
                // long sum stays shallow.
                boolean chain = e.a.op == Op.ARITH && e.a.text.equals("*") == e.text.equals("*");
                String left = chain ? a.text.substring(1, a.text.length() - 1) : a.text;
                return new Code("(" + left + " " + e.text + " " + b.text + ")", join(a.vars, b.vars));
            }
            case IF: {
                Code a = value(e.a, taken);
                Code b = value(e.b, taken);
                return choose(e.c, taken, a, b);
            }
            default:
                return choose(e, taken, new Code("1", Set.of()), new Code("0", Set.of()));
        }
    }

    private static long flag(boolean b) {
        return b ? 1 : 0;
    }

    /**
     * What {@code e} computes, with a bool as 0 or 1, or null when it overflows. Only loop exits
     * and ranges use this. The guest still computes every value.
     */
    private Long evaluate(Expr e, List<Integer> taken) {
        switch (e.op) {
            case LIT:
                return Long.parseLong(e.text);
            case FLAG:
                return flag(e.flag);
            case LOCAL:
                return computed.get(e.id);
            case INPUT:
                return taken.get(e.id) == null ? Long.valueOf(0) : computed.get(taken.get(e.id));
            case SELECTED:
                return flag(taken.get(e.id) != null);
            case IF: {
                Long c = evaluate(e.c, taken);
                return c == null ? null : evaluate(c != 0 ? e.a : e.b, taken);
            }
            default:
                break;
        }
        Long a = evaluate(e.a, taken);
        if (a == null) return null;
        if (e.op == Op.NOT) return flag(a == 0);
        if ((e.op == Op.AND && a == 0) || (e.op == Op.OR && a != 0)) return a;
        Long b = e.op == Op.NEG ? Long.valueOf(0) : evaluate(e.b, taken);
        if (b == null || e.op == Op.AND || e.op == Op.OR) return b;
        if (e.op == Op.COMPARE) {
            int order = a.compareTo(b);
            return switch (e.text) {
                case "==" -> flag(order == 0);
                case "!=" -> flag(order != 0);
                case "<=" -> flag(order <= 0);
                case ">=" -> flag(order >= 0);
                case "<" -> flag(order < 0);
                default -> flag(order > 0);
            };
        }
        try {
            if (e.op == Op.NEG) return Math.negateExact(a);
            return switch (e.text) {
                case "+" -> Math.addExact(a, b);
                case "-" -> Math.subtractExact(a, b);
                default -> Math.multiplyExact(a, b);
            };
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    private Typed lower(Expr e, List<Integer> taken, Ty type) {
        if (dry) return new Typed(new Code("0", Set.of()), null, type);
        return new Typed(value(e, taken), evaluate(e, taken), type);
    }

    private int store(Typed value) {
        if (dry) return 0;
        body.append("  val int s").append(values).append(" = ").append(value.code.text).append(";\n");
        computed.add(value.known);
        return values++;
    }

    private Typed initializer() {
        if (!is("await")) {
            Expr e = expr();
            return lower(e, List.of(), typeOf(e));
        }
        int where = at++;
        Site site;
        if (is("select")) {
            site = sites.get(select());
        } else {
            int from = at;
            String name = name();
            Slot slot = known(from, name);
            if (slot.holds != Holds.FUTURE) throw failAt(from, "TYPE", name + " is not a Future");
            if (slot.nest != loops.size()) {
                throw failAt(from, "SCOPE", name + " would be awaited on every pass of this loop");
            }
            if (slot.used) throw failAt(from, "SCOPE", name + " was already awaited");
            slot.used = true;
            site = sites.get(slot.id);
        }
        if (dry) return lower(null, List.of(), site.type);
        if (site.winner == null && site.arms.stream().allMatch(arm -> counters.get(arm.wins) >= arm.limit)) {
            throw failAt(where, "EXHAUSTED", site.arms.stream().anyMatch(arm -> arm.limit == 0)
                ? "every arm of this select has a false guard or has reached its limit" : "every arm of this select has reached its limit");
        }
        if (site.winner == null) throw failAt(where, "NEVER_READY", "no arm of this select can ever commit");
        return lower(site.winner.body, site.taken, site.type);
    }

    private String fresh() {
        int where = at;
        String name = name();
        if (slots.containsKey(name)) throw failAt(where, "SCOPE", name + " is already declared");
        return name;
    }

    private void bind(String name, Slot slot) {
        slot.nest = loops.size();
        slots.put(name, slot);
        names.add(name);
    }

    /** Every Future declared since {@code from} must have been awaited. */
    private void settled(int from) {
        for (String name : names.subList(from, names.size())) {
            Slot s = slots.get(name);
            if (s.holds == Holds.FUTURE && !s.used) {
                throw new Rejection("UNUSED_FUTURE", "this Future is never awaited", s.line, s.col);
            }
        }
    }

    private void declare() {
        boolean constant = eat("const");
        boolean writable = !constant || eat("mut");
        boolean mutable = !constant && !eat("val");
        if (mutable) need("let");
        if (is("Channel")) {
            if (!writable) throw fail("TYPE", "a Channel binds with val");
            at++;
            Ty type = typeArgument();
            String name = fresh();
            need("=", "Channel", ".", "new");
            int where = at;
            expectType(where + 1, typeArgument(), type);
            need("(");
            if (token().text.equals("0")) throw fail("UNSUPPORTED", "unbuffered channels are not in this profile");
            int capacity = number(BigInteger.valueOf(256), "LIMIT").intValueExact();
            need(")");
            bind(name, new Slot(Holds.CHANNEL, channels.size(), type, 0, 0));
            channels.add(new Channel(type, capacity, new ArrayDeque<>()));
            return;
        }
        Ty declared = null;
        boolean future = eat("Future");
        if (!future) declared = tryType();
        else if (is("<")) declared = typeArgument();
        Token named = token();
        String name = fresh();
        if (declared == null && !future && eat(":")) declared = scalarType();
        need("=");
        if (any("nb", "try", "do")) throw waitMode();
        int from = at;
        if (is("select") && (future || declared == null)) {
            int id = select();
            if (declared != null) expectType(from, sites.get(id).type, declared);
            bind(name, new Slot(Holds.FUTURE, id, null, named.line, named.col));
            return;
        }
        if (future) throw fail("TYPE", "a Future is initialized by select");
        if (is("select")) throw fail("TYPE", "select yields a Future, use await select");
        Typed result = initializer();
        if (declared != null) expectType(from, result.type, declared);
        Slot slot = new Slot(Holds.VALUE, store(result), result.type, 0, 0);
        slot.mutable = mutable;
        bind(name, slot);
    }

    private Rejection waitMode() {
        if (is("nb")) return fail("SYNTAX", "nb select is retired, use select or await select");
        return fail("UNSUPPORTED", "try select and do select are not in this profile");
    }

    /** {@code ++} or {@code --}, as the operator it applies, or null. */
    private String counting() {
        return pair("+", "+") ? "+" : pair("-", "-") ? "-" : null;
    }

    private void assign() {
        String by = counting();
        int where = at;
        String name = name();
        Slot slot = known(where, name);
        if (!slot.mutable) throw failAt(where, "TYPE", name + " is not a let value");
        if (by == null) by = counting();
        Typed value;
        if (by == null && pair("<", "-")) {
            int from = at;
            value = initializer();
            expectType(from, value.type, slot.type);
        } else {
            expectType(where, slot.type, Ty.INT);
            Expr right = node(Op.LIT, "1", null, null);
            if (by == null) {
                by = pair("+", "=") ? "+" : pair("-", "=") ? "-" : pair("*", "=") ? "*" : null;
                if (by == null) throw fail("SYNTAX", "set needs <-, +=, -=, *=, ++ or --");
                int from = at;
                Typed given = initializer();
                expectType(from, given.type, Ty.INT);
                right = leaf(Op.LOCAL, store(given), Ty.INT, false);
            }
            value = lower(node(Op.ARITH, by, leaf(Op.LOCAL, slot.id, Ty.INT, false), right), List.of(), Ty.INT);
        }
        int id = store(value);
        if (!dry) slot.id = id;
    }

    /** The value a loop depends on. A dry pass only checks, so any value will do. */
    private long decide(int where, Expr e) {
        return decide(where, e, "loop cannot be followed");
    }

    private long decide(int where, Expr e, String problem) {
        if (dry) return 0;
        Long n = evaluate(e, List.of());
        if (n == null) throw failAt(where, "UNSUPPORTED", "this value overflows, so the " + problem);
        return n;
    }

    private long bound() {
        int where = at;
        Expr e = expr();
        expectType(where, typeOf(e), Ty.INT);
        return decide(where, e);
    }

    private void step() {
        if (!dry && ++steps > 256) {
            throw fail("LIMIT", loops.isEmpty() ? "main exceeds 256 statements" : "loops run more than 256 statements");
        }
    }

    /** A loop is checked once without effects, then followed pass by pass. */
    private void loop() {
        enter();
        String word = token().text;
        boolean outer = dry;
        int count = sites.size();
        at++;
        String name = null;
        long low = 0;
        long high = 0;
        boolean more = true;
        if (word.equals("for")) {
            if (token().kind != Kind.WORD || !nextIs(1, "in")) {
                throw fail("UNSUPPORTED", "only for name in start..end is in this profile");
            }
            name = fresh();
            at++;
            low = bound();
            if (!pair(".", ".")) throw fail("SYNTAX", "expected ..");
            boolean inclusive = eat("=");
            high = bound();
            more = inclusive ? low <= high : low < high;
            if (more && !inclusive) high--;
        }
        int start = at;
        dry = true;
        loops.addLast(new Activation(names.size(), new HashMap<>()));
        pass(start, word, name, low);
        loops.removeLast();
        sites.subList(count, sites.size()).clear();
        dry = outer;
        int after = at;
        if (word.equals("loop") && is("while")) {
            throw fail("UNSUPPORTED", "loop with a trailing while is not in this profile, end the loop with ;");
        }
        if (!dry) {
            loops.addLast(new Activation(names.size(), new HashMap<>()));
            while (more && pass(start, word, name, low)) {
                more = name == null || low < high;
                if (more && name != null) low++;
            }
            loops.removeLast();
        }
        at = after;
        depth--;
    }

    /** One pass through a loop. False when the loop ends here. */
    private boolean pass(int start, String word, String name, long n) {
        at = start;
        step();
        operators = 0;
        if (word.equals("while")) {
            Expr c = condition();
            if (decide(start, c) == 0 && !dry) return false;
        }
        boolean open = eat("do");
        boolean braced = eat("{");
        if (!open && !braced) need("{");
        int from = loops.getLast().from;
        if (name != null) {
            int id = store(new Typed(new Code(literal(n), Set.of()), n, Ty.INT));
            bind(name, new Slot(Holds.VALUE, id, Ty.INT, 0, 0));
        }
        Exit exit = Exit.NONE;
        while (exit == Exit.NONE && !(braced ? is("}") : any("end", "done"))) exit = statement();
        if (exit == Exit.NONE) at++;
        settled(from);
        List<String> own = names.subList(from, names.size());
        own.forEach(slots::remove);
        own.clear();
        return exit != Exit.BREAK;
    }

    /** {@code break;} or {@code continue;}, when this pass takes it. */
    private Exit leave(boolean taken, boolean inIf) {
        Exit exit = is("break") ? Exit.BREAK : Exit.CONTINUE;
        if (loops.isEmpty()) throw fail("SYNTAX", token().text + " outside a loop");
        at++;
        if (inIf) lastSemicolon();
        else need(";");
        settled(loops.getLast().from);
        return taken && !dry ? exit : Exit.NONE;
    }

    /** Runs one statement and its separator. */
    private Exit statement() {
        step();
        operators = 0;
        if (any("loop", "while", "for")) {
            loop();
            eat(";");
            return Exit.NONE;
        }
        if (any("break", "continue")) return leave(true, false);
        if (is("if") || (is("do") && nextIs(1, "if"))) {
            boolean prefixed = eat("do");
            int from = ++at;
            Expr c = condition();
            String close = eat("{") ? "}" : "fi";
            if (close.equals("fi")) opener(prefixed);
            if (!any("break", "continue")) {
                throw fail("UNSUPPORTED", "a statement if can only break or continue in this profile");
            }
            Exit exit = leave(decide(from, c) != 0, true);
            need(close);
            eat(";");
            return exit;
        }
        if (!loops.isEmpty() && any("return", "^")) {
            throw fail("UNSUPPORTED", "return inside a loop is not in this profile, use break");
        }
        simple();
        need(";");
        return Exit.NONE;
    }

    private void simple() {
        if (eat("set")) {
            assign();
            return;
        }
        if (any("val", "const", "let")) {
            declare();
            return;
        }
        if (is("await")) {
            store(initializer());
            return;
        }
        if (is("select")) throw fail("UNUSED_FUTURE", "bind this Future or use await select");
        if (any("nb", "try", "do")) throw waitMode();
        int where = at;
        int id;
        if (eat("writech")) {
            id = channel();
            need(",");
        } else if (nextIs(1, "<<")) {
            id = channel();
            at++;
        } else {
            throw fail("SYNTAX", "expected a declaration, write, await or return");
        }
        int from = at;
        Expr e = expr();
        Channel channel = channels.get(id);
        expectType(from, typeOf(e), channel.type);
        if (dry) return;
        if (channel.queue.size() >= channel.capacity) {
            throw failAt(where, "WOULD_BLOCK", "this write can never complete, the channel is full");
        }
        channel.queue.addLast(store(lower(e, List.of(), channel.type)));
        for (Site site : sites) commit(site);
    }

    private String program() {
        eat("pub");
        if (!eat("susp")) need("suspends");
        need("fnc", "main", "(", ")", ":");
        if (!(eat("int") || eat("i64") || eat("int64"))) throw fail("TYPE", "main returns int");
        need("{");
        while (!any("return", "^")) statement();
        at++;
        operators = 0;
        int from = at;
        Typed result = initializer();
        expectType(from, result.type, Ty.INT);
        need(";", "}");
        if (token().kind != Kind.END) throw fail("SYNTAX", "expected the end of the file");
        if (!selects) throw fail("SYNTAX", "main has no select");
        settled(0);
        return String.join("", helpers) + "pub fnc main(): int {\n" + body + "  return " + result.code.text + ";\n}\n";
    }
}
