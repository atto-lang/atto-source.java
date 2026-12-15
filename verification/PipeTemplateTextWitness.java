package dev.oreslang.parser;

/** Bounded exhaustive static host witness, not a compiler or guest proof. */
public final class PipeTemplateTextWitness {
    private static final char[] ALPHABET = {'a', '|', '#', '\\', '$', '{', '}', '"', '\'', '`', '\n'};
    private static final String[] TAGS = {"", "a", "aa", "333", "<<EOF", "###", "${", "{", "@", "\"", "$", "a$a"};
    private static long checked;

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("case " + checked);
    }

    private static String encode(String text) {
        return text.replace("\\", "\\\\").replace("|", "\\|").replace("$", "\\$");
    }

    private static void roundTrip(String text) {
        for (String tag : TAGS) {
            String input = (tag.isEmpty() ? "@|" : "@@" + tag + "|")
                    + encode(text) + tag + "|#tail";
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

    private static void check(String input, String expected, String remaining) {
        checked++;
        var span = PipeTemplateText.scan(input, 0);
        require(span.value().equals(expected) && input.substring(span.end()).equals(remaining));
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
        require(!PipeTemplateText.hasOpener("@Doc", 0));
        require(!PipeTemplateText.hasOpener("@#|", 0));
        require(!PipeTemplateText.hasOpener("@333|", 0));
        check("@@##|A |# B##|;", "A |# B", ";");
        check("@@EOF|a || b |> f EOF\\|EOF|", "a || b |> f EOF|", "");
        check("@@"+ "x".repeat(64) + "|v" + "x".repeat(64) + "|", "v", "");
        check("@@${|${\\|${|", "${|", "");
        check("@@{|\\${|", "$", "");
        check("@@aa|aaa|", "a", "");
        check("@@A|a|A|", "a|", "");
        reject("@@" + "x".repeat(65) + "|x|", "E_PIPE_TEMPLATE_FENCE_LIMIT");
        reject("@@|x|", "E_PIPE_TEMPLATE_EMPTY_TAG");
        reject("@@x y|", "E_PIPE_TEMPLATE_TAG_CHAR");
        reject("@@é|", "E_PIPE_TEMPLATE_TAG_CHAR");
        reject("@@x\\y|", "E_PIPE_TEMPLATE_TAG_CHAR");
        reject("@@EOF", "E_PIPE_TEMPLATE_OPENER");
        reject("@@EOF|x eof|", "E_PIPE_TEMPLATE_UNTERMINATED");
        reject("@|x\\", "E_PIPE_TEMPLATE_UNTERMINATED");
        reject("@|${name}|", "E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED");
        reject("@|\\\\${name}|", "E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED");
        System.out.println("checked " + checked + " round-trip/boundary/negative cases; plus 3 opener controls");
    }
}
