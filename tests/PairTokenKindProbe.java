package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.parser.Token.Type.*;

/** Actual bounded lowerer token-stream probe; not lexer/parser/guest qualification. */
public final class PairTokenKindProbe {
    private static Token t(Token.Type kind, String text) {
        return new Token(kind, text, 1, 1, kind == STRING ? '"' : '\0');
    }
    private static List<Token> program() {
        return List.of(t(FNC,"fnc"),t(IDENT,"main"),t(LPAREN,"("),t(RPAREN,")"),t(COLON,":"),t(IDENT,"int"),t(LBRACE,"{"),
            t(CONST,"const"),t(IDENT,"x"),t(COLON_ASSIGN,":="),t(INT,"42"),t(SEMICOLON,";"),
            t(CONST,"const"),t(IDENT,"Pair"),t(LT,"<"),t(IDENT,"int"),t(GT,">"),t(IDENT,"p"),t(EQUAL,"="),t(IDENT,"x"),t(SEMICOLON,";"),
            t(CONST,"const"),t(IDENT,"q"),t(EQUAL,"="),t(IDENT,"Pair"),t(DOT,"."),t(OF,"of"),t(LPAREN,"("),t(STRING,"k"),t(COMMA,","),t(INT,"7"),t(RPAREN,")"),t(SEMICOLON,";"),
            t(RETURN,"return"),t(IDENT,"p"),t(DOT,"."),t(IDENT,"value"),t(SEMICOLON,";"),t(RBRACE,"}"),t(EOF,""));
    }
    public static void main(String[] args) {
        var input = program();
        var lowered = LocalConstantPair.lower(input);
        if (lowered == input || lowered.stream().anyMatch(x -> x.type() == OF || x.lexeme().equals("Pair")))
            throw new AssertionError("valid factory or alias did not lower");
        long slots = lowered.stream().filter(x -> x.type() == IDENT && x.lexeme().startsWith("__atto_pair_local_")).count();
        if (slots != 5) throw new AssertionError("unexpected scalar slots " + slots);
        int rejected = 0;
        for (int i : new int[]{1,5,13,15,24,26}) {
            Token original = input.get(i);
            for (Token.Type kind : Token.Type.values()) {
                if (kind == original.type()) continue;
                var mutated = new ArrayList<>(input);
                mutated.set(i,t(kind,original.lexeme()));
                try {
                    LocalConstantPair.lower(mutated);
                    throw new AssertionError("wrong token kind admitted at " + i + ": " + kind);
                } catch (IllegalArgumentException expected) { rejected++; }
            }
        }
        if (rejected != 6 * (Token.Type.values().length - 1)) throw new AssertionError("incomplete mutation corpus");
        System.out.println("PAIR_TOKEN_KIND_PASS positive=1 rejected=" + rejected);
    }
}
