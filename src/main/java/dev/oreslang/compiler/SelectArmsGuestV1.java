package dev.oreslang.compiler;

/**
 * Direct JVM output for portable static select arms. {@link SelectArmsV1}
 * checks a program and lowers it to scalar Atto; this class turns that lowered
 * form into one Java class with checked 64-bit arithmetic. The generated class
 * contains no Atto interpreter.
 */
public final class SelectArmsGuestV1 {
    private final String text;
    private int at;

    private SelectArmsGuestV1(String text) { this.text = text; }

    /**
     * @return source of {@code AttoGuest}: {@code run()} returns what main
     *     returns, and {@code main} prints it
     * @throws SelectArmsV1.Rejection with the shared diagnostic
     */
    public static String emitJava(String source) {
        return new SelectArmsGuestV1(SelectArmsV1.lower(source)).program();
    }

    private String program() {
        var out = new StringBuilder("public final class AttoGuest {\n"
                + "    private AttoGuest() { }\n"
                + "    public static void main(String[] args) { System.out.println(run()); }\n");
        while (at < text.length()) {
            boolean entry = eat("pub ");
            need("fnc ");
            String name = word();
            need("(");
            var parameters = new StringBuilder();
            while (!eat(")")) {
                if (eat(", ")) parameters.append(", ");
                need("int ");
                parameters.append("long ").append(word());
            }
            need(": int {\n");
            out.append("    ").append(entry ? "public" : "private").append(" static long ")
                    .append(entry ? "run" : name).append('(').append(parameters).append(") {\n");
            while (!eat("}\n")) {
                need("  ");
                out.append("        ").append(statement()).append('\n');
            }
            out.append("    }\n");
        }
        return out.append("}\n").toString();
    }

    private String statement() {
        if (eat("val int ")) {
            String name = word();
            need(" = ");
            return "final long " + name + " = " + end(";\n") + ";";
        }
        if (eat("return ")) return "return " + end(";\n") + ";";
        need("if ");
        String left = value();
        need(" ");
        String comparison = eat("== ") ? "==" : eat("< ") ? "<" : ">";
        if (comparison.equals(">")) need("> ");
        String right = end(" then return ");
        return "if (" + left + " " + comparison + " " + right + ") return " + end("; fi\n") + ";";
    }

    private String end(String terminator) {
        String value = value();
        need(terminator);
        return value;
    }

    private String value() {
        if (eat("(")) {
            String left = value();
            while (!eat(")")) {
                String method = eat(" + ") ? "addExact" : eat(" - ") ? "subtractExact" : "multiplyExact";
                if (method.equals("multiplyExact")) need(" * ");
                left = "Math." + method + "(" + left + ", " + value() + ")";
            }
            return left;
        }
        String name = word();
        if (Character.isDigit(name.charAt(0))) return name + "L";
        if (!eat("(")) return name;
        var arguments = new StringBuilder();
        while (!eat(")")) {
            if (eat(", ")) arguments.append(", ");
            arguments.append(value());
        }
        return name + "(" + arguments + ")";
    }

    private String word() {
        int start = at;
        while (at < text.length() && Character.isLetterOrDigit(text.charAt(at))) at++;
        if (at == start) throw unexpected();
        return text.substring(start, at);
    }

    private boolean eat(String expected) {
        if (!text.startsWith(expected, at)) return false;
        at += expected.length();
        return true;
    }

    private void need(String expected) {
        if (!eat(expected)) throw unexpected();
    }

    // Only reachable if the lowering and this reader disagree.
    private IllegalStateException unexpected() {
        return new IllegalStateException("unexpected lowered select arms text at offset " + at);
    }
}
