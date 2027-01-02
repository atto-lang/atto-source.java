package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;

import static dev.oreslang.parser.Token.Type.*;

/**
 * Opt-in build-time lowering for the two-to-eight word integer read-loan profile.
 * No runtime dispatch, reflection or fallback. The generated JVM descriptors
 * promise primitive components only, never native register placement.
 */
public final class ByvalPairSource {
    private final List<Token> tokens;
    private int position;
    private record Signature(int scalars, Parser.LoanFormal first, Parser.LoanFormal second, String resultType) {
        int loans() { return first == null ? 0 : second == null ? 1 : 2; }
    }
    private final Map<String, Signature> signatures = new HashMap<>();
    private final Map<String, Set<String>> dependencies = new HashMap<>();
    private Set<String> calls;
    private int operands;
    private final Set<String> bindings = new HashSet<>();
    private String root;
    private record Leaf(String path, String type) {}
    private record Layout(List<Leaf> fields, int bytes, int alignment) {}
    private List<Leaf> paths;

    private ByvalPairSource(String source) {
        if (source.length() > 16384 || source.indexOf('\0') >= 0)
            throw new IllegalArgumentException("E_BYVAL_INPUT");
        tokens = new Lexer(source).scan();
        if (tokens.size() > 2049) throw new IllegalArgumentException("E_BYVAL_BUDGET");
    }

    public static String compile(String source) {
        return new ByvalPairSource(source).module();
    }

    private Token token() { return tokens.get(position); }
    private IllegalArgumentException error(String reason) {
        return new IllegalArgumentException("E_BYVAL_" + reason + " at line " + token().line());
    }

    private boolean take(Token.Type kind) {
        if (token().type() != kind) return false;
        position++;
        return true;
    }

    private void need(Token.Type kind) {
        if (!take(kind)) throw error("EXPECTED_" + kind);
    }

    private boolean word(String text) {
        return token().type() == IDENT && token().lexeme().equals(text);
    }

    private void requireWord(String text) {
        if (!word(text)) throw error("EXPECTED_" + text);
        position++;
    }

    private String name() {
        String value = token().lexeme();
        if (token().type() != IDENT || !value.matches("[a-zA-Z_][a-zA-Z_0-9]{0,63}")
                || value.equals("u64") || value.equals("main"))
            throw error("NAME");
        position++;
        return value;
    }

    private String header() {
        need(DEFINE);
        need(STRUCT);
        String type = name();
        need(AS);
        return type;
    }

    private static int width(String type) {
        return switch (type) {
            case "i32", "u32" -> 4;
            case "i64", "u64" -> 8;
            default -> 0;
        };
    }

    // Require the same padding-free layout as the native profile. Earlier definitions only,
    // so recursive references and unresolved ownership are both rejected.
    private void layouts() {
        Map<String, Layout> known = new HashMap<>();
        do {
            root = header();
            if (width(root) != 0 || known.size() >= 16 || known.containsKey(root)) throw error("LAYOUT");
            int bytes = 0, alignment = 1;
            List<Leaf> fields = new ArrayList<>();
            Set<String> names = new HashSet<>();
            while (!take(END)) {
                String type = token().lexeme();
                need(IDENT);
                String field = name();
                if (!names.add(field)) throw error("LAYOUT");
                need(SEMICOLON);
                Layout nested = known.get(type);
                int size = width(type);
                if (size == 0 && nested == null) throw error("LAYOUT");
                int align = nested == null ? size : nested.alignment();
                if (bytes % align != 0) throw error("LAYOUT");
                alignment = Math.max(alignment, align);
                bytes += nested == null ? size : nested.bytes();
                if (nested == null) {
                    fields.add(new Leaf(field, type));
                } else {
                    for (Leaf child : nested.fields()) {
                        if (child.path().chars().filter(c -> c == '.').count() >= 4)
                            throw error("LAYOUT");
                        fields.add(new Leaf(field + "." + child.path(), child.type()));
                    }
                }
                if (fields.size() > 8) throw error("LAYOUT");
            }
            if (fields.isEmpty() || bytes % alignment != 0) throw error("LAYOUT");
            known.put(root, new Layout(List.copyOf(fields), bytes, alignment));
        } while (token().type() == DEFINE);
        Layout layout = known.get(root);
        if (layout.alignment() != 8 || layout.bytes() < 16) throw error("LAYOUT");
        paths = layout.fields();
    }

    private String binding() {
        String value = name();
        if (!bindings.add(value)) throw error("DUPLICATE");
        return value;
    }

    private Parser.LoanFormal loan(boolean allowRebind) {
        var formal = Parser.readLoanFormal(tokens, position);
        if (!allowRebind && formal.rebindable()) throw error("MODE");
        var param = formal.parameter();
        if (!root.equals(param.type().borrowedTarget().name())) throw error("LAYOUT");
        position = formal.end() - 1;
        binding(); // also enforce the profile's identifier and duplicate checks
        return formal;
    }

    private String scalar(Map<String, String> scalars) {
        if (token().type() == INT) {
            String digits = token().lexeme();
            if (!digits.matches("0|[1-9][0-9]{0,19}")) throw error("LITERAL");
            try {
                String bits = Long.toString(Long.parseUnsignedLong(digits)) + "L";
                position++;
                return bits;
            } catch (NumberFormatException e) {
                throw error("LITERAL");
            }
        }
        String value = scalars.get(name());
        if (value == null) throw error("SCALAR");
        return value;
    }

    // Only the selected local JVM parameter slots are reassigned. No caller
    // storage or reference is materialized, including for conditional updates.
    private String assignment(String parameter, String next, boolean rebind,
                              Map<String, String> scalars) {
        boolean conditional = take(IF);
        if (!conditional && !word("set")) return "";
        if (!rebind) throw error("FIXED");
        if (next == null) throw error("REPLACEMENT");
        String guard = "";
        if (conditional) {
            String lhs = scalar(scalars);
            need(EQ);
            String rhs = scalar(scalars);
            need(DO);
            guard = "if (" + lhs + " == " + rhs + ") ";
        }
        requireWord("set");
        requireWord(parameter);
        Token arrow = token();
        need(LT);
        if (token().line() != arrow.line() || token().column() != arrow.column() + 1)
            throw error("ARROW");
        need(MINUS);
        readMarker(false);
        requireWord(next);
        need(SEMICOLON);
        if (conditional) need(FI);
        StringBuilder update = new StringBuilder(guard).append("{ ");
        for (int i = 0; i < paths.size(); i++)
            update.append(slot(false, i)).append(" = ").append(slot(true, i)).append("; ");
        return update.append("} ").toString();
    }

    private static String slot(boolean second, int index) {
        return (second ? "right" : "left") + index;
    }

    private void appendLoan(StringBuilder signature, boolean second) {
        for (int i = 0; i < paths.size(); i++) {
            if (second || i > 0) signature.append(", ");
            signature.append(width(paths.get(i).type()) == 4 ? "int " : "long ").append(slot(second, i));
        }
    }

    private String module() {
        layouts();
        StringBuilder out = new StringBuilder("""
                public final class AttoPair {
                    private static int checkedMultiply(int a, int b) {
                        long product = Integer.toUnsignedLong(a) * Integer.toUnsignedLong(b);
                        if ((product >>> 32) != 0) throw new ArithmeticException("u32 overflow");
                        return (int) product;
                    }
                    private static int checkedAdd(int a, int b) {
                        int sum = a + b;
                        if (Integer.compareUnsigned(sum, a) < 0) throw new ArithmeticException("u32 overflow");
                        return sum;
                    }
                    private static long checkedMultiply(long a, long b) {
                        if (Math.unsignedMultiplyHigh(a, b) != 0)
                            throw new ArithmeticException("u64 overflow");
                        return a * b;
                    }
                    private static long checkedAdd(long a, long b) {
                        long sum = a + b;
                        if (Long.compareUnsigned(sum, a) < 0)
                            throw new ArithmeticException("u64 overflow");
                        return sum;
                    }
                """);
        int start = position;
        functions(null);
        position = start;
        functions(out);
        // Remove leaves until every export is accounted for, including unused ones.
        Set<String> resolved = new HashSet<>();
        while (resolved.size() < signatures.size()) {
            int before = resolved.size();
            dependencies.forEach((fn, targets) -> {
                if (resolved.containsAll(targets)) resolved.add(fn);
            });
            if (before == resolved.size()) throw error("CALLEE");
        }
        return out.append("}\n").toString();
    }

    // A null output collects signatures using the same grammar as emission.
    private void functions(StringBuilder out) {
        do {
            need(FNC);
            String fn = name();
            if (out == null && (signatures.containsKey(fn) || signatures.size() >= 32)) throw error("SYMBOL");
            need(LPAREN);
            bindings.clear();
            Map<String, String> scalars = new HashMap<>();
            StringBuilder signature = new StringBuilder("(");
            boolean scalarOnly = false;
            while (word("u64")) {
                if (scalars.size() == 9) throw error("PREFIX");
                position++;
                String slot = "a" + scalars.size();
                scalars.put(binding(), slot);
                signature.append("long ").append(slot);
                if (token().type() == RPAREN) {
                    scalarOnly = true;
                    break;
                }
                signature.append(", ");
                need(COMMA);
            }
            var first = scalarOnly ? null : loan(true);
            var second = take(COMMA) ? loan(false) : null;
            String parameter = first == null ? null : first.parameter().name();
            String next = second == null ? null : second.parameter().name();
            if (!scalarOnly) appendLoan(signature, false);
            if (next != null) appendLoan(signature, true);
            need(RPAREN);
            if (!take(COLON)) need(ARROW);
            String resultType = token().lexeme();
            if (width(resultType) == 0) throw error("TYPE");
            need(IDENT);
            need(LBRACE);
            if (out == null) {
                signatures.put(fn, new Signature(scalars.size(), first, second, resultType));
                while (!take(RBRACE)) {
                    if (token().type() == EOF || token().type() == LBRACE) throw error("BODY");
                    position++;
                }
                continue;
            }
            calls = new HashSet<>();
            dependencies.put(fn, calls);
            String update = scalarOnly ? "" : assignment(parameter, next, first.rebindable(), scalars);
            need(RETURN);
            operands = 0;
            String expression = product(parameter, next, scalars, resultType);
            while (take(PLUS))
                expression = (resultType.startsWith("i") ? "Math.addExact(" : "checkedAdd(") + expression + "," + product(parameter, next, scalars, resultType) + ")";
            need(SEMICOLON);
            need(RBRACE);
            out.append("    public static ").append(width(resultType) == 4 ? "int" : "long")
                    .append(" atto_pair_").append(fn)
                    .append(signature).append(") { ").append(update)
                    .append("return ").append(expression).append("; }\n");
        } while (token().type() != EOF);
    }

    // A copy can be elided only at a read argument: every leaf is a
    // primitive, no identity escapes and the temporary has no destructor.
    private void readMarker(boolean argument) {
        boolean copy = argument && word("copy");
        if ((!copy && !word("borrow")) || tokens.get(position + 1).type() != BANG) return;
        Token marker = token();
        position++;
        Token bang = token();
        position++;
        if (marker.line() != bang.line() || bang.column() != marker.column() + marker.lexeme().length() ||
                (token().line() == bang.line() && token().column() <= bang.column() + 1))
            throw error(copy ? "COPY" : "BORROW");
    }

    private String product(String parameter, String next, Map<String, String> scalars, String resultType) {
        String value = operand(parameter, next, scalars, resultType);
        while (take(STAR))
            value = (resultType.startsWith("i") ? "Math.multiplyExact(" : "checkedMultiply(") + value + "," + operand(parameter, next, scalars, resultType) + ")";
        return value;
    }

    private String operand(String parameter, String next, Map<String, String> scalars, String resultType) {
        // Bound the nesting depth of the generated javac expression.
        if (++operands > 64) throw error("EXPRESSION_LIMIT");
        String source = name();
        if (take(LPAREN)) {
            Signature target = signatures.get(source);
            if (bindings.contains(source) || target == null) throw error("CALLEE");
            if (!target.resultType().equals(resultType)) throw error("TYPE");
            calls.add(source);
            List<String> args = new ArrayList<>();
            for (int i = 0; i < target.scalars(); i++) {
                if (i != 0) need(COMMA);
                if (target.loans() == 0 && parameter != null && (word(parameter) || word(next))
                        && tokens.get(position + 1).type() == DOT) {
                    args.add(projection(name().equals(next), "u64"));
                } else args.add(scalar(scalars));
            }
            if (target.loans() != 0) {
                if (parameter == null) throw error("ORIGIN");
                if (target.scalars() != 0) need(COMMA);
                for (int i = 0; i < target.loans(); i++) {
                    if (i > 0) need(COMMA);
                    readMarker(true);
                    if (!word(parameter) && !word(next)) throw error("ORIGIN");
                    boolean second = name().equals(next);
                    for (int field = 0; field < paths.size(); field++) args.add(slot(second, field));
                }
            }
            need(RPAREN);
            return "atto_pair_" + source + "(" + String.join(",", args) + ")";
        }
        if (scalars.containsKey(source)) {
            if (!resultType.equals("u64")) throw error("TYPE");
            return scalars.get(source);
        }
        if (!source.equals(parameter) && !source.equals(next)) throw error("ORIGIN");
        return projection(source.equals(next), resultType);
    }

    private String projection(boolean second, String resultType) {
        need(DOT);
        String field = name();
        while (take(DOT)) {
            if (field.length() > 324) throw error("FIELD");
            field += "." + name();
        }
        for (int index = 0; index < paths.size(); index++) {
            Leaf leaf = paths.get(index);
            if (!leaf.path().equals(field)) continue;
            if (!leaf.type().equals(resultType)) throw error("TYPE");
            return slot(second, index);
        }
        throw error("FIELD");
    }
}
