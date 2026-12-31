package dev.oreslang.parser;

/** Exercises the production lexical scanners, not the AST, type checker or guest runtime. */
public final class PipeTemplateInterpolationWitness {
    private static int checked;
    private static final String[] TAGS = {"", "a", "aa", "333", "<<EOF", "###", "${", "{", "@", "\"", "$", "a$a"};
    private static final char[] ALPHABET = {'a', '|', '#', '\\', '$', '{', '}', '"', '\'', '`', '\n'};

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("case " + checked);
    }

    private static PipeTemplateText.TemplateSpan scan(String source) {
        return PipeTemplateText.scanTemplate(source, 0, 0, new TemplateBoundaries.Budget());
    }

    private static String encode(String value) {
        return value.replace("\\", "\\\\").replace("|", "\\|").replace("$", "\\$");
    }

    private static String legacyText(String value) {
        return value.replace("\\", "\\\\").replace("$", "\\$").replace("`", "\\`");
    }

    private static void check(String text, String tag, String expression, String right) {
        String prefix = tag.isEmpty() ? "@|" : "@@" + tag + "|";
        // The expression begins with a space when needed to avoid a complete
        // escaped-close or closing delimiter at the same source position.
        String input = prefix + encode(text) + "${" + expression + "}" + encode(right) + tag + "|;tail";
        var span = scan(input);
        checked++;
        require(span.dynamic());
        require(span.value().equals(legacyText(text) + "${" + expression + "}" + legacyText(right)));
        require(input.substring(span.end()).equals(";tail"));
        String backtick = "`" + span.value() + "`;tail";
        require(TemplateBoundaries.backtickEnd(backtick, 1, 0, new TemplateBoundaries.Budget(), false)
                == span.value().length() + 1);
    }

    private static void enumerate(String text, int remaining) {
        for (String tag : TAGS) {
            check(text, tag, "f(\"}\", /* } */ 1)", "");
            check("", tag, "f(\"}\", /* } */ 1)", text);
        }
        if (remaining == 0) return;
        for (char ch : ALPHABET) enumerate(text + ch, remaining - 1);
    }

    private static void reject(String input, String code) {
        checked++;
        try { scan(input); }
        catch (IllegalArgumentException expected) { require(expected.getMessage().contains(code)); return; }
        throw new AssertionError("unexpected acceptance: " + input);
    }

    public static void main(String[] args) {
        enumerate("", 4);
        check("café 漢字 😀\r\n", "SQL", "f(\"SQL|}\")", "`\\$|");
        check("", "EOF", "@@X|nested } EOF| X|", "!");
        check("", "EOF", "`nested ${@|} |}`", "");
        check("", "EOF", "f(1 // EOF| }\r\n)", "");
        check("", "EOF", "f(/* /* } */ EOF| */ 1)", "");
        check("", "EOF", "a | b", "");
        check("", "EOF", "f(#\"}\")", "");
        check("", "EOF", "{a: {b: 1}}", "");
        String legacy = "`outer ${@@EOF|} ` EOF|}` tail";
        checked++;
        require(TemplateBoundaries.backtickEnd(legacy, 1, 0, new TemplateBoundaries.Budget(), false)
                == legacy.lastIndexOf('`'));
        String repeated = "@|" + "${x}".repeat(1024) + "|";
        checked++;
        require(scan(repeated).dynamic());
        reject("@|" + "${x}".repeat(1025) + "|", "count limit");
        reject("@|" + "${`".repeat(17) + "x" + "`}".repeat(17) + "|", "nesting limit");
        reject("@|${" + "{".repeat(256) + "x" + "}".repeat(257) + "|", "brace nesting limit");
        reject("@|${" + "/*".repeat(129) + "x" + "*/".repeat(129) + "x}|", "comment nesting limit");
        reject("@|${}|", "empty");
        reject("@|${  }|", "empty");
        reject("@|${f(\"}\")|", "unterminated template interpolation");
        reject("@|${f(\"oops)}|", "unterminated quoted");
        reject("@|${f(/* oops)}|", "unterminated comment");
        reject("@|${f(|\"raw\"|)}|", "E_PIPE_TEMPLATE_RAW_NESTING_UNSUPPORTED");
        reject("@|${@@bad tag|x}|", "E_PIPE_TEMPLATE_TAG_CHAR");
        checked++;
        try { PipeTemplateText.scan("@@SQL|SELECT ${value}SQL|", 0); }
        catch (IllegalArgumentException expected) {
            require(expected.getMessage().equals("E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED"));
            System.out.println("PASS " + checked + " dynamic boundary cases (including static SQL rejection)");
            return;
        }
        throw new AssertionError("static SQL accepted a hole");
    }
}
