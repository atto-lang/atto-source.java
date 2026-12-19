package dev.oreslang.parser;

/** Original source spans and decoded text segments, not expression evaluation. */
public final class PipeTemplatePartsWitness {
    private static int checked;
    private static void require(boolean ok) { if (!ok) throw new AssertionError("case " + checked); }
    private static String encode(String s) { return s.replace("\\", "\\\\").replace("|", "\\|").replace("$", "\\$"); }
    private static void visit(String value, int depth) {
        for (String tag : new String[]{"", "a", "aa", "333", "<<EOF", "###", "${", "{", "@", "\"", "$", "a$a"}) {
            String open = tag.isEmpty() ? "@|" : "@@" + tag + "|";
            String expr = "f(\"}\", /* } */ 1)";
            String source = open + encode(value) + "${" + expr + "}" + encode(value) + tag + "|;tail";
            var parts = PipeTemplateText.scanParts(source, 0);
            require(parts.text().equals(java.util.List.of(value, value)) && parts.holes().size() == 1);
            var h = parts.holes().getFirst();
            require(source.substring(h.begin(), h.end()).equals(expr) && source.substring(parts.end()).equals(";tail"));
            checked++;
        }
        if (depth > 0) for (char ch : "a|#\\${}\"'`\n".toCharArray()) visit(value+ch, depth-1);
    }
    public static void main(String[] args) {
        visit("", 4);
        String s = "@@EOF|α😀${@@X|} X|}middle${`x`}EOF|";
        var p = PipeTemplateText.scanParts(s, 0);
        require(p.text().equals(java.util.List.of("α😀", "middle", "")) && p.holes().size() == 2);
        require(s.substring(p.holes().get(0).begin(),p.holes().get(0).end()).equals("@@X|} X|"));
        require(s.substring(p.holes().get(1).begin(),p.holes().get(1).end()).equals("`x`"));
        require(checked == 193260);
        System.out.println("PASS " + checked + " segment cases plus 1 mixed-mode control");
    }
}
