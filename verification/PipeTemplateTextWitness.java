package dev.oreslang.parser;

/** Bounded exhaustive host witness; not a parser, guest or full-language proof. */
public final class PipeTemplateTextWitness {
    private static final char[] ALPHABET = {'a', '|', '#', '\\', '$', '{', '}', '"', '\'', '`', '\n'};
    private static long checked;

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("case " + checked);
    }

    private static String encode(String text) {
        return text.replace("\\", "\\\\").replace("|", "\\|").replace("${", "\\${");
    }

    private static void roundTrip(String text) {
        for (int n = 0; n <= 3; n++) {
            String fence = "#".repeat(n);
            String input = "@" + fence + "|" + encode(text) + "|" + fence + "#tail";
            PipeTemplateText.Span span = PipeTemplateText.scan(input, 0);
            checked++;
            require(span.value().equals(text));
            require(input.substring(span.end()).equals("#tail"));
        }
    }

    private static void enumerate(String text, int remaining) {
        roundTrip(text);
        if (remaining == 0) return;
        for (char ch : ALPHABET) enumerate(text + ch, remaining - 1);
    }

    private static void reject(String input, String code) {
        checked++;
        try {
            PipeTemplateText.scan(input, 0);
            throw new AssertionError("unexpected acceptance");
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().equals(code));
        }
    }

    public static void main(String[] args) {
        enumerate("", 5);
        roundTrip("café 漢字 😀\r\n");
        roundTrip("\\n \\d ${name}");
        require(PipeTemplateText.openingPipe("@Doc", 0) == -1);
        require(PipeTemplateText.openingPipe("@#symbol", 0) == -1);
        require(PipeTemplateText.scan("@##|A |# B|##", 0).value().equals("A |# B"));
        require(PipeTemplateText.scan("@#|a || b |> f|#", 0).value().equals("a || b |> f"));
        require(PipeTemplateText.scan("@" + "#".repeat(32) + "|x|" + "#".repeat(32), 0).value().equals("x"));
        reject("@" + "#".repeat(33) + "|x|", "E_PIPE_TEMPLATE_FENCE_LIMIT");
        reject("@##|x|#", "E_PIPE_TEMPLATE_UNTERMINATED");
        reject("@|x\\", "E_PIPE_TEMPLATE_UNTERMINATED");
        reject("@|${name}|", "E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED");
        reject("@|\\\\${name}|", "E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED");
        System.out.println("checked " + checked + " round-trip/negative cases; plus 5 boundary controls");
    }
}
