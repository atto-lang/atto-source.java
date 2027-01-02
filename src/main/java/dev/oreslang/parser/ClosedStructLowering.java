package dev.oreslang.parser;

import java.util.*;
import static dev.oreslang.parser.Token.Type.*;

/**
 * Scalar replacement for one closed entry with immutable, nonescaping struct
 * values. Each value keeps its nominal identity even if it occupies no slots.
 * Every integer operation survives as a separate, ordered instruction, even
 * if a later constructor, unused argument or projection discards its result.
 */
public final class ClosedStructLowering {
    public record Step(String op, long literal, int left, int right) {}
    public record Plan(boolean exported, List<Step> steps, int result) {
        public Plan { steps = List.copyOf(steps); }

        // Only compiler-created registers and parsed decimal integers enter
        // the scalar program. Never splice identifiers or arbitrary source.
        public String scalarSource() {
            var out = new StringBuilder(exported ? "pub " : "");
            out.append("fnc main(): int {\n");
            for (int i = 0; i < steps.size(); i++) {
                Step s = steps.get(i);
                out.append("const int atto_slot_").append(i).append(" = ");
                if (s.op.equals("literal")) out.append(s.literal);
                else out.append("atto_slot_").append(s.left).append(' ').append(s.op)
                        .append(" atto_slot_").append(s.right);
                out.append(";\n");
            }
            return out.append("return atto_slot_").append(result).append(";\n}\n").toString();
        }
    }

    public static Plan compile(String source) {
        if (source.length() > 1_048_576) throw new IllegalArgumentException("E_SOURCE_LIMIT: struct source");
        return new ClosedStructLowering(new Lexer(source).scan()).program();
    }

    // Called only on freshly scanned source, never on externally supplied tokens.
    static List<Token> lower(List<Token> input) {
        if (input.size() < 5) return input;
        int head = input.get(1).type() == PUB ? 2 : 1;
        if (!(input.getFirst().type() == DEFINE &&
                Set.of("struct", "constructor", "mtd").contains(input.get(head).lexeme()))
                && !input.getFirst().lexeme().equals("constructor")) return input;
        for (int i = 1; i + 2 < input.size(); i++) {
            if (input.get(i).type() == DOUBLE_COLON && input.get(i + 1).type() == IDENT
                    && input.get(i + 1).lexeme().equals("make")
                    && (input.get(i + 2).type() == LPAREN || input.get(i + 2).type() == LBRACE)) {
                Plan plan = new ClosedStructLowering(input).program();
                return new Lexer(plan.scalarSource()).scan();
            }
        }
        return input;
    }

    private record Value(String type, int slot, Long payload, boolean absent, List<Value> fields) {
        static Value typed(String type) { return new Value(type, -1, null, false, List.of()); }
        static Value constant(String type, Long n) { return new Value(type, -1, n, false, List.of()); }
        Value supplied(boolean omitted) { return new Value(type, slot, payload, omitted, fields); }
    }
    private record Default(Value literal, int begin, int end) {}
    private record Param(String type, String name, Default omitted, Value onNone) {}
    private record Key(String owner, String name) {}
    private record Member(Key key, List<Param> params, String result, int body) {}
    private record Arg(String label, Value value) {}
    private static final Set<String> RESERVED = Set.of("int", "bool", "i64", "int64", "boolean",
            "Option", "Some", "None", "self", "constructor", "with", "mtd", "_", "omit",
            "main", "Pointer", "Arc", "Mutex", "Atomic", "Weak", "Rc", "Channel", "ActorRef",
            "string", "String", "void", "Record", "Tuple", "Result", "List", "Array");
    private final List<Token> tokens;
    private final List<Step> ops = new ArrayList<>();
    private final Map<String,List<Param>> owners = new LinkedHashMap<>();
    private final Set<String> genericOwners = new HashSet<>();
    private final Map<String,String> vars = new HashMap<>();
    private final Map<Key,StructOverloads<Member>> groups = new LinkedHashMap<>();
    private final Set<Member> active = new HashSet<>();
    private int pos, work, depth, count;
    private boolean checking;

    private ClosedStructLowering(List<Token> tokens) {
        this.tokens = tokens;
        if (tokens.size() > 32768) throw error("E_SOURCE_LIMIT", "token budget");
        // String contents may have the same spelling as punctuation or a keyword.
        for (Token t : tokens) {
            switch (t.type()) {
                case STRING, TEMPLATE_LITERAL, SYMBOL_LITERAL, FLOAT, IMAG, UNSAFE ->
                    throw new IllegalArgumentException("E_TYPE: unsupported token at " + t.line() + ":" + t.column());
                default -> {}
            }
        }
    }
    private Token token() { return tokens.get(pos); }
    private String word() { return token().lexeme(); }
    private boolean is(String s) { return word().equals(s); }
    private IllegalArgumentException error(String code, String reason) {
        return new IllegalArgumentException(code + ": " + reason + " at " + token().line() + ":" + token().column());
    }
    private void charge() {
        if (++work > 262144) throw error("E_SOURCE_LIMIT", "struct resolution budget");
    }
    private void advance() {
        charge();
        if (token().type() == EOF) throw error("E_SYNTAX", "unexpected end");
        pos++;
    }
    private boolean eat(String s) {
        if (!is(s)) return false;
        advance();
        return true;
    }
    private void need(String s) {
        if (!eat(s)) throw error("E_SYNTAX", "expected " + s);
    }
    private String name() {
        String s = word();
        if (token().type() != IDENT || s.length() > 128 || RESERVED.contains(s))
            throw error("E_SYNTAX", "expected nonreserved identifier");
        advance();
        return s;
    }
    private static boolean scalar(String t) { return t.equals("int") || t.equals("bool"); }
    private static boolean option(String t) { return t.equals("int?") || t.equals("bool?"); }
    private String type() {
        if (eat("int") || eat("int64") || eat("i64")) return "int";
        if (eat("bool") || eat("boolean")) return "bool";
        var n = name();
        if (vars.containsKey(n)) return vars.get(n);
        return specialized(n);
    }
    private String specialized(String n) {
        if (!genericOwners.contains(n)) return n;
        need("<");
        String arg;
        if (eat("int")) arg = "int";
        else if (eat("bool")) arg = "bool";
        else throw error("E_TYPE", "scalar owner type argument required");
        need(">");
        return n + "<" + arg + ">";
    }
    private void require(Value v, String type) {
        if (!v.type.equals(type)) throw error("E_TYPE", "expected " + type + ", found " + v.type);
    }
    private Value instruction(String op, long n, int left, int right) {
        if (checking) return Value.typed("int");
        if (ops.size() >= 1024) throw error("E_SOURCE_LIMIT", "scalar operation budget");
        ops.add(new Step(op, n, left, right));
        return new Value("int", ops.size() - 1, null, false, List.of());
    }
    private Value literal() {
        if (eat("true")) return Value.constant("bool", 1L);
        if (eat("false")) return Value.constant("bool", 0L);
        boolean negative = eat("-");
        if (token().type() != INT) throw error("E_TYPE", "expected literal");
        String digits = word().replace("_", "");
        try {
            long n = Long.parseLong((negative ? "-" : "") + digits);
            advance();
            return Value.constant("int", n);
        } catch (NumberFormatException e) {
            throw error("E_TYPE", "decimal i64 literal required");
        }
    }
    private Value materialize(Value v) {
        return v.type.equals("int") && v.payload != null
                ? instruction("literal", v.payload, -1, -1) : v;
    }
    private Value optionLiteral(String expected, boolean allowBare) {
        if (eat("None")) return Value.typed(expected == null ? "None" : expected);
        boolean wrapped = eat("Some");
        if (wrapped) need("(");
        else if (!allowBare) throw error("E_TYPE", "expected Some or None");
        Value v = literal();
        if (wrapped) need(")");
        Value result = Value.constant(v.type + "?", v.payload);
        if (expected != null) require(result, expected);
        return result;
    }
    private Value fallback(String t) {
        if (option(t)) return optionLiteral(t, true);
        Value v = literal();
        require(v, t);
        return v;
    }
    private boolean adjacent(String first, String second) {
        if (!is(first)) return false;
        Token next = tokens.get(pos + 1);
        return next.lexeme().equals(second) && token().line() == next.line()
                && next.column() == token().column() + first.length();
    }
    private static int index(List<Param> ps, String name) {
        for (int i = 0; i < ps.size(); i++) if (ps.get(i).name.equals(name)) return i;
        return -1;
    }
    // Validate every scalar default in its declaration environment. Replay
    // only the winning, omitted defaults, against already evaluated slots.
    private Default defaultExpr(String type, List<Param> prior) {
        if (option(type)) return new Default(fallback(type), -1, -1);
        if (!scalar(type)) throw error("E_TYPE", "scalar default required");
        var bindings = new HashMap<String,Value>();
        for (Param p : prior) bindings.put(p.name, Value.typed(p.type));
        int start = pos;
        boolean previous = checking;
        checking = true;
        require(expr(bindings, false, 0), type);
        checking = previous;
        return new Default(null, start, pos);
    }

    private Value evaluateDefault(Param param, Map<String,Value> bound) {
        Default fallback = param.omitted;
        if (fallback.literal != null) return fallback.literal;
        int saved = pos;
        pos = fallback.begin;
        Value result = expr(bound, false, 0);
        if (pos != fallback.end) throw error("E_SYNTAX", "invalid default expression");
        require(result, param.type);
        pos = saved;
        return result;
    }

    private Param parameter(List<Param> prior, boolean formal, Set<String> inferred) {
        if (prior.size() >= 32) throw error("E_SOURCE_LIMIT", "slot budget");
        String n = null;
        boolean optional = false;
        if (formal && token().type() == IDENT && (tokens.get(pos + 1).type() == COLON
                || (tokens.get(pos + 1).type() == QUESTION && pos + 2 < tokens.size()
                    && tokens.get(pos + 2).type() == COLON))) {
            n = name();
            optional = eat("?");
            need(":");
        }
        if (formal) inferred.add(word());
        String t;
        if (formal && eat("Option")) {
            need("<"); t = type(); need(">");
            if (!scalar(t)) throw error("E_TYPE", "scalar Option required");
            t += "?";
        } else {
            t = type();
            if (formal && scalar(t) && !adjacent("?", "?=") && eat("?")) t += "?";
        }
        if (n == null) {
            n = name();
            optional = formal && !adjacent("?", "?") && !adjacent("?", "?=") && eat("?");
        }
        if (index(prior, n) >= 0) throw error("E_DUPLICATE", "repeated slot " + n);
        if (!formal) return new Param(t, n, null, null);
        Value none = null;
        Default omitted = null;
        if (option(t)) {
            if (eat("?=")) none = fallback(t);
            else if (adjacent("?", "?")) { advance(); advance(); none = fallback(t); }
        }
        if (optional) {
            if (adjacent("?", "?=")) { advance(); advance(); omitted = defaultExpr(t, prior); }
            else if (option(t)) omitted = new Default(Value.typed(t), -1, -1);
            else throw error("E_TYPE", "scalar omission needs a default");
        }
        return new Param(t, n, omitted, none);
    }

    private void declaration() {
        if (!eat("define")) { need("constructor"); need("("); var owner = type(); need(")");
            signature(new Key(owner, ""), List.of(), true); return; }
        eat("pub");
        if (!eat("struct")) { member(null); return; }
        String owner = name();
        if (owners.containsKey(owner) || genericOwners.contains(owner))
            throw error("E_DUPLICATE", "duplicate owner");
        if (!eat("<")) { shape(owner); return; }
        String variable = name(); need(">");
        if (owner.equals(variable) || owners.containsKey(variable) || genericOwners.contains(variable))
            throw error("E_TYPE", "ambiguous owner variable");
        genericOwners.add(owner);
        int start = pos;
        for (String t : List.of("int", "bool")) {
            pos = start;
            vars.put(variable, t);
            shape(owner + "<" + t + ">");
            vars.remove(variable);
        }
    }
    private void shape(String owner) {
        if (owners.size() >= 32) throw error("E_SOURCE_LIMIT", "owner budget");
        String close = eat("as") ? "end" : "}";
        if (close.equals("}")) need("{");
        var fields = new ArrayList<Param>();
        while (!is(close)) {
            var f = parameter(fields, false, null);
            if (!scalar(f.type) && !owners.containsKey(f.type))
                throw error("E_TYPE", "unknown or recursive field type");
            fields.add(f);
            if (!eat(";") && !is(close) && token().line() == tokens.get(pos - 1).line())
                throw error("E_SYNTAX", "field separator required");
        }
        advance();
        owners.put(owner, List.copyOf(fields));
        if (eat("with")) {
            need("{");
            while (!eat("}")) { eat("pub"); member(owner); }
        }
    }
    private void member(String owner) {
        boolean ctor = eat("constructor");
        if (!ctor) need("mtd");
        if (owner == null) { need("on"); owner = type(); if (ctor) eat("with"); }
        var key = new Key(owner, ctor ? "" : name());
        var parameters = new ArrayList<String>();
        if (!ctor && eat("<")) {
            do {
                String v = name();
                if (parameters.size() == 2 || vars.containsKey(v) || owners.containsKey(v)
                        || genericOwners.contains(v) || parameters.contains(v))
                    throw error("E_TYPE", "invalid scalar type parameter");
                parameters.add(v);
            } while (eat(","));
            need(">");
        }
        // Closed domain: at most four concrete signatures per method.
        // Any intersecting vectors collide in the same nominal overload group.
        int start = pos;
        for (int mask = 0; mask < (1 << parameters.size()); mask++) {
            pos = start;
            for (int i = 0; i < parameters.size(); i++)
                vars.put(parameters.get(i), (mask & (1 << i)) == 0 ? "int" : "bool");
            signature(key, parameters, false);
            parameters.forEach(vars::remove);
        }
    }
    private void signature(Key key, List<String> variables, boolean explicitOwner) {
        if (++count > 128) throw error("E_SOURCE_LIMIT", "member budget");
        need("(");
        var ps = new ArrayList<Param>();
        var inferred = new HashSet<String>();
        if (!eat(")")) {
            do { ps.add(parameter(ps, true, inferred)); } while (eat(","));
            need(")");
        }
        if (!inferred.containsAll(variables)) throw error("E_TYPE", "uninferable type parameter");
        String result = key.owner;
        if (!key.name.isEmpty()) {
            need(":"); result = type();
            if (!scalar(result)) throw error("E_TYPE", "expected scalar return");
        } else if (explicitOwner) { need(":"); need("self"); }
        var member = new Member(key, List.copyOf(ps), result, pos);
        var signature = ps.stream().map(f ->
                new StructOverloads.Slot(f.name, f.type, f.omitted != null)).toList();
        if (!groups.computeIfAbsent(key, k -> new StructOverloads<>()).add(signature, member))
            throw error("E_DUPLICATE", "overlapping signatures on " + key.owner);
        need("{");
        int balance = 1;
        while (balance > 0) {
            if (is("{")) balance++;
            if (is("}")) balance--;
            advance();
        }
    }

    private Value product(String owner, List<Value> fields) {
        var layout = owners.get(owner);
        if (fields.size() != layout.size()) throw error("E_ARITY", "wrong number of fields");
        for (int i = 0; i < fields.size(); i++) require(fields.get(i), layout.get(i).type);
        return new Value(owner, -1, null, false, List.copyOf(fields));
    }
    private Value assignments(String owner, Map<String,Value> env) {
        var fields = owners.get(owner);
        var values = new Value[fields.size()];
        while (!is("}")) {
            need("self"); need(".");
            int i = index(fields, name());
            if (i == -1) throw error("E_TYPE", "unknown field");
            if (values[i] != null) throw error("E_STRUCT_INIT", "repeated initialization");
            need("=");
            values[i] = expr(env, false, 0);
            require(values[i], fields.get(i).type);
            if (!eat(";") && !is("}")) throw error("E_SYNTAX", "expected semicolon");
        }
        for (Value v : values) if (v == null) throw error("E_STRUCT_INIT", "missing initialization");
        return product(owner, Arrays.asList(values));
    }
    private Value body(Member m, Value receiver, Map<String,Value> env) {
        int saved = pos;
        pos = m.body;
        if (!active.add(m)) throw error("E_STRUCT_INIT", "constructor delegation cycle");
        if (active.size() > 32) throw error("E_SOURCE_LIMIT", "delegation budget");
        Value result;
        need("{");
        if (!m.key.name.isEmpty()) {
            env.put("self", receiver);
            need("return"); result = expr(env, false, 0); need(";");
        } else if (eat("constructor")) {
            result = call(receiver, "", env, false);
            need(";");
        } else if (eat("if")) {
            need("(");
            Value v = expr(env, false, 0);
            boolean condition;
            if (eat("is")) { need("omitted"); condition = v.absent; }
            else if (eat("==")) {
                if (!option(v.type)) throw error("E_TYPE", "expected Option comparison");
                condition = Objects.equals(v.payload, optionLiteral(v.type, false).payload);
            } else { require(v, "bool"); condition = Long.valueOf(1).equals(v.payload); }
            need(")");
            // Both paths must be valid. Emit only the selected closed path.
            boolean before = checking;
            checking = before || !condition;
            need("{"); Value yes = assignments(m.key.owner, env); need("}");
            checking = before || condition;
            need("else"); need("{"); Value no = assignments(m.key.owner, env); need("}");
            checking = before;
            result = condition ? yes : no;
        } else result = assignments(m.key.owner, env);
        need("}");
        require(result, m.result);
        active.remove(m);
        pos = saved;
        return result;
    }
    private Value call(Value receiver, String method, Map<String,Value> env, boolean main) {
        var group = groups.get(new Key(receiver.type, method));
        if (group == null) throw error("E_TYPE", "unknown constructor or method");
        need("(");
        var args = new ArrayList<Arg>();
        boolean named = false;
        if (!eat(")")) {
            do {
                if (args.size() >= 32) throw error("E_ARITY", "argument limit");
                String label = null;
                if (token().type() == IDENT && Set.of(COLON, EQUAL).contains(tokens.get(pos + 1).type())) {
                    label = name(); advance(); named = true;
                } else if (named) throw error("E_SYNTAX", "positional after named");
                Value v;
                if (eat("_") || eat("omit")) v = null;
                else if (is("Some") || is("None")) v = optionLiteral(null, false);
                else v = expr(env, main, 0);
                args.add(new Arg(label, v));
            } while (eat(","));
            need(")");
        }
        // Place the already evaluated operands once. A hole cannot shift
        // subsequent values left or participate as a nominal type.
        Value[] slots = new Value[32];
        boolean[] used = new boolean[32];
        int width = 0;
        for (int i = 0; i < args.size(); i++) {
            Arg arg = args.get(i);
            int slot = i;
            if (arg.label != null) {
                slot = group.position(arg.label);
                if (slot == -1) throw error("E_ARGUMENT_LABEL", "unknown argument " + arg.label);
                if (slot < 0) throw error("E_ARGUMENT_LABEL", "inconsistent labels for " + arg.label);
            }
            if (used[slot]) throw error("E_DUPLICATE", "argument supplied twice");
            used[slot] = true;
            slots[slot] = arg.value;
            width = Math.max(width, slot + 1);
        }
        var types = new ArrayList<String>(width);
        for (int i = 0; i < width; i++) types.add(slots[i] == null ? null : slots[i].type);
        var match = group.select(types);
        if (match.target() == null) throw error(match.code(), receiver.type
                + (method.isEmpty() ? "::make" : "." + method) + " " + match.reason());
        Member best = match.target();
        var bound = new HashMap<String,Value>();
        for (int i = 0; i < best.params.size(); i++) {
            var f = best.params.get(i);
            Value v = slots[i];
            // Select from the original input. A default of None must not
            // also trigger the supplied-None default.
            if (v == null) v = evaluateDefault(f, bound).supplied(true);
            else if (v.type.equals("None")) v = f.onNone == null ? Value.typed(f.type) : f.onNone;
            else v = v.supplied(false);
            bound.put(f.name, v);
        }
        return body(best, receiver, bound);
    }
    private Value atom(Map<String,Value> env, boolean main) {
        if (token().type() == INT || is("-") || is("true") || is("false")) return materialize(literal());
        if (eat("(")) { Value v = expr(env, main, 0); need(")"); return v; }
        String n = eat("self") ? "self" : name();
        if (main) n = specialized(n);
        if (main && owners.containsKey(n)) {
            need("::"); need("make");
            if (!eat("{")) return call(Value.typed(n), "", env, true);
            var values = new ArrayList<Value>();
            if (!eat("}")) {
                do {
                    if (values.size() >= 32) throw error("E_ARITY", "field count");
                    values.add(expr(env, true, 0));
                } while (eat(","));
                need("}");
            }
            return product(n, values);
        }
        var v = env.get(n);
        if (v == null && n.equals("self") && !main)
            throw error("E_STRUCT_INIT", "self is unavailable during construction");
        if (v == null) throw error("E_TYPE", "unknown or premature binding " + n);
        if (!eat(".")) return v;
        var layout = owners.get(v.type);
        if (layout == null) throw error("E_TYPE", "expected struct receiver");
        String field = name();
        if (main && is("(")) return call(v, field, env, true);
        int i = index(layout, field);
        if (i < 0) throw error("E_TYPE", "unknown field");
        return checking ? Value.typed(layout.get(i).type) : v.fields.get(i);
    }
    private Value expr(Map<String,Value> env, boolean main, int priority) {
        if (++depth > 48) throw error("E_SOURCE_LIMIT", "expression depth");
        Value value = atom(env, main);
        for (;;) {
            int prec = is("*") ? 2 : (is("+") || is("-")) ? 1 : 0;
            if (prec <= priority) break;
            String op = word(); advance();
            Value rhs = expr(env, main, prec);
            require(value, "int"); require(rhs, "int");
            value = instruction(op, 0, value.slot, rhs.slot);
        }
        depth--;
        return value;
    }
    private Plan program() {
        while (is("define") || is("constructor")) declaration();
        if (owners.isEmpty()) throw error("E_TYPE", "missing struct declaration");
        checking = true;
        for (var group : groups.values()) for (var m : group.values()) {
            var fields = owners.get(m.key.owner);
            if (fields == null) throw error("E_TYPE", "unknown member owner");
            if (index(fields, m.key.name) >= 0) throw error("E_DUPLICATE", "method shadows field");
            var formal = new HashMap<String,Value>();
            for (var f : m.params) {
                if (!scalar(f.type) && !option(f.type) && !owners.containsKey(f.type))
                    throw error("E_TYPE", "unknown parameter type");
                formal.put(f.name, Value.typed(f.type));
            }
            body(m, Value.typed(m.key.owner), formal);
        }
        checking = false;
        boolean exported = eat("pub");
        need("fnc"); need("main"); need("("); need(")"); need(":"); need("int"); need("{");
        var locals = new HashMap<String,Value>();
        while (eat("const")) {
            String type = type(), n = name();
            if (!owners.containsKey(type)) throw error("E_TYPE", "unknown local type");
            if (owners.containsKey(n) || genericOwners.contains(n) || locals.containsKey(n))
                throw error("E_DUPLICATE", "ambiguous local");
            need("=");
            Value value = expr(locals, true, 0);
            require(value, type);
            need(";");
            locals.put(n, value);
        }
        need("return"); var value = expr(locals, true, 0); require(value, "int"); need(";"); need("}");
        if (token().type() != EOF) throw error("E_SYNTAX", "unexpected trailing source");
        return new Plan(exported, ops, value.slot);
    }
}
