package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static dev.oreslang.parser.Token.Type.*;

public final class SchemaHeaderTokenTest {
    private static int checks;
    private static List<Token> tokens(String text) {
        var map = Map.of("define", DEFINE, "pub", PUB, "extends", EXTENDS, "implements", IMPLEMENTS,
                "conforms", CONFORMS, "as", AS, "end", END, "class", CLASS, "contract", CONTRACT, ",", COMMA);
        var out = new ArrayList<Token>();
        for (String s : text.replace(",", " , ").strip().split("\\s+"))
            out.add(new Token(map.getOrDefault(s, IDENT), s, 1, out.size() + 1));
        out.add(new Token(EOF, "", 1, out.size() + 1));
        return out;
    }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("check " + checks);
        checks++;
    }
    private static void reject(List<Token> tokens) {
        try { SchemaHeader.parseTokens(tokens); }
        catch (IllegalArgumentException expected) { check(true); return; }
        throw new AssertionError("accepted invalid tokens");
    }
    public static void main(String[] args) {
        var clauses = List.of("extends Z", "implements A,B", "conforms C,D");
        String expected = "define pub schema X extends Z implements A, B conforms C, D as";
        for (int i=0;i<3;i++) for (int j=0;j<3;j++) if (i!=j) {
            int k=3-i-j;
            var h=SchemaHeader.parseTokens(tokens("define pub schema X " + clauses.get(i) + " " + clauses.get(j) + " " + clauses.get(k) + " as"));
            check(h.format().equals(expected));
            check(h.equals(SchemaHeader.parseTokens(tokens(h.format()))));
        }
        check(SchemaHeader.parseTokens(tokens("define schema X as")).format().equals("define schema X as"));
        for (String bad : List.of("define schema X extends A,B as", "define schema X conforms A,A as",
                "define schema X implements A implements B as", "define class X as", "define schema X as end",
                "define schema X conforms as", "define schema X", "define schema X extends A extends B as",
                "define schema X conforms A, as", "define schema contract as", "define schema schema as",
                "define schema X<T> as", "define schema " + "x".repeat(65) + " as")) reject(tokens(bad));
        reject(List.of());
        var trailing = tokens("define schema X as");
        trailing.add(new Token(IDENT,"extra",1,10));
        reject(trailing);
        var oversized = new ArrayList<Token>();
        for (int i=0;i<258;i++) oversized.add(new Token(IDENT,"x",1,i));
        reject(oversized);
        int sequences = 0, accepted = 0;
        for (int len = 0, count = 1; len <= 5; len++, count *= 3) {
            for (int n = 0; n < count; n++) {
                int code = n, mask = 0;
                StringBuilder header = new StringBuilder("define schema X");
                for (int j = 0; j < len; j++) {
                    int clause = code % 3;
                    code /= 3;
                    mask |= 1 << clause;
                    header.append(' ').append(clauses.get(clause));
                }
                header.append(" as");
                sequences++;
                if (Integer.bitCount(mask) != len) {
                    reject(tokens(header.toString()));
                } else {
                    var h = SchemaHeader.parseTokens(tokens(header.toString()));
                    String canonical = "define schema X";
                    for (int j = 0; j < 3; j++) if ((mask & (1 << j)) != 0)
                        canonical += " " + clauses.get(j).replace(",", ", ");
                    check(h.format().equals(canonical + " as"));
                    check(h.equals(SchemaHeader.parseTokens(tokens(h.format()))));
                    accepted++;
                }
            }
        }
        check(sequences == 364 && accepted == 16);
        System.out.println(sequences + " bounded clause sequences; " + accepted + " accepted");
        System.out.println(checks + " schema token-parser checks passed");
    }
}
