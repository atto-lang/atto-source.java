package dev.oreslang.fp64;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.parser.Token.Type.*;

// Explicit closed guest backend. No source identifier or literal spelling
// is copied to Java. A generated class is returned only after full admission.
public final class BoundedFP64 {
    private final List<Token> tokens;
    private int at, nodes, length;
    private String owner, selector;

    private BoundedFP64(String source) {
        if (source.length() > 65536) throw error("E_SOURCE_LIMIT");
        tokens = new Lexer(source).scan();
    }
    public static String compile(String source) {
        return new BoundedFP64(source).program();
    }
    private IllegalArgumentException error(String code) {
        return new IllegalArgumentException(code + " at token " + at);
    }
    private Token peek() { return tokens.get(at); }
    private boolean eat(Token.Type type) {
        if (peek().type() != type) return false;
        at++;
        return true;
    }
    private void need(Token.Type type) {
        if (!eat(type)) throw error("E_LAYOUT_SYNTAX");
    }
    private String name() {
        String value = peek().lexeme();
        need(IDENT);
        if (value.equals("_") || value.equals("int") || value.equals("float")) throw error("E_RESERVED");
        return value;
    }
    private void word(String expected) {
        if (peek().type() != IDENT || !peek().lexeme().equals(expected)) throw error("E_LAYOUT_SYNTAX");
        at++;
    }
    private long integer() {
        String sign = eat(MINUS) ? "-" : "";
        String digits = peek().lexeme();
        if (!eat(INT)) throw error("E_LAYOUT_TYPE");
        try { return Long.parseLong(sign + digits.replace("_","")); }
        catch (NumberFormatException ex) { throw error("E_LAYOUT_TYPE"); }
    }
    private String literal() {
        boolean negative = eat(MINUS);
        String digits = peek().lexeme();
        if (!eat(FLOAT)) throw error("E_LAYOUT_TYPE");
        double value = Double.parseDouble(digits.replace("_",""));
        if (!Double.isFinite(value)) throw error("E_LAYOUT_TYPE");
        return Double.toHexString(negative ? -value : value);
    }
    private String cell(boolean read) {
        word(owner);
        boolean getter = read && eat(DOT);
        if (getter) word("get");
        need(getter ? LPAREN : LBRACKET);
        String index;
        if (selector != null && peek().type() == IDENT && selector.equals(peek().lexeme())) {
            at++;
            index = "checked(i)";
        } else {
            long k = integer();
            if (k < 0 || k >= length) throw error("E_LAYOUT_BOUNDS");
            index = Long.toString(k);
        }
        need(getter ? RPAREN : RBRACKET);
        return "b[" + index + "]";
    }
    private void spend() {
        if (++nodes > 128) throw error("E_SOURCE_LIMIT");
    }
    private String expr(int depth, int min) {
        if (depth >= 32) throw error("E_SOURCE_LIMIT");
        spend();
        String left;
        if (eat(MINUS)) left = "(-" + expr(depth+1,3) + ")";
        else if (eat(LPAREN)) {
            left = expr(depth+1,0);
            need(RPAREN);
        } else if (peek().type() == IDENT) left = cell(true);
        else left = literal();
        while (true) {
            String op = switch (peek().type()) {
                case STAR -> "*";
                case PLUS -> "+";
                case MINUS -> "-";
                default -> "";
            };
            int prec = op.equals("*") ? 2 : 1;
            if (op.isEmpty() || prec < min) return left;
            spend();
            at++;
            left = "(" + left + op + expr(depth+1,prec+1) + ")";
        }
    }
    private String program() {
        eat(PUB);
        need(FNC);
        String entry = name();
        need(LPAREN);
        if (entry.equals("probe")) {
            word("int");
            selector = name();
        } else if (!entry.equals("main")) throw error("E_ENTRY");
        need(RPAREN);
        if (!eat(COLON)) need(ARROW);
        word("int");
        need(LBRACE);
        need(VAL);
        word("Array");
        need(LT);
        word("float");
        need(GT);
        owner = name();
        if (owner.equals(selector)) throw error("E_RESERVED");
        need(EQUAL);
        need(LBRACKET);
        List<String> cells = new ArrayList<>();
        while (!eat(RBRACKET)) {
            if (cells.size() == 256) throw error("E_SOURCE_LIMIT");
            cells.add(literal());
            if (!eat(COMMA)) { need(RBRACKET); break; }
        }
        need(SEMICOLON);
        length = cells.size();
        StringBuilder out = new StringBuilder("public final class Guest {\n");
        out.append("private static int checked(long i){if(i<0 || i>=").append(length)
           .append(")throw new IndexOutOfBoundsException(\"E_LAYOUT_BOUNDS\"); return (int)i;}\n");
        out.append("public static long run(").append(selector == null ? "" : "long i")
           .append("){double[] b={").append(String.join(",",cells)).append("};\n");
        int steps = 0;
        while (!eat(RETURN)) {
            if (++steps > 1024) throw error("E_SOURCE_LIMIT");
            nodes = 0;
            boolean prefix = eat(DO);
            if (prefix || eat(IF)) {
                if (prefix) need(IF);
                String left = expr(0,0);
                String cmp;
                if (eat(NEQ) || eat(BANG_EQUAL)) cmp = "!=";
                else if (eat(EQ) || eat(EQUAL_EQUAL)) cmp = "==";
                else throw error("E_LAYOUT_SYNTAX");
                String right = expr(0,0);
                boolean braced = !prefix && eat(LBRACE);
                // Bare THEN is kept for migration-compatible inputs.
                if (prefix || (!braced && !eat(DO))) need(THEN);
                need(RETURN);
                out.append("if(").append(left).append(cmp).append(right)
                   .append(")return ").append(integer()).append("L;\n");
                need(SEMICOLON);
                need(braced ? RBRACE : FI);
            } else {
                String target = cell(false);
                need(EQUAL);
                out.append(target).append('=').append(expr(0,0)).append(";\n");
                need(SEMICOLON);
            }
        }
        out.append("return ").append(integer()).append("L;}}\n");
        need(SEMICOLON);
        need(RBRACE);
        need(EOF);
        return out.toString();
    }
}
