package dev.oreslang;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Parser;
import dev.oreslang.parser.Token;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** How the parser reads `key := value`; PairValueGuestTest runs programs with pairs. */
final class InlinePairLiteralParserTest {
    private static Object parse(String body) {
        return Parser.parseStrictAtto("pub fnc main(): void { " + body + " return; }");
    }
    private static void rejects(String body, String diagnostic) {
        var e = assertThrows(IllegalArgumentException.class, () -> parse(body));
        assertTrue(e.getMessage().contains(diagnostic), e::getMessage);
    }
    @Test void atomicTokenDoesNotJoinAcrossTrivia() {
        var tokens = new Lexer("x:=5 x: =5 x:/* gap */=5 x::y").scan();
        assertEquals(1L, tokens.stream().filter(t -> t.type() == Token.Type.COLON_ASSIGN).count());
        assertEquals(2L, tokens.stream().filter(t -> t.type() == Token.Type.COLON).count());
        assertEquals(1L, tokens.stream().filter(t -> t.type() == Token.Type.DOUBLE_COLON).count());
    }
    @Test void mapAndRecordInlineFactoryEquivalence() {
        assertEquals(parse("val r = Record.of(x := 5);"), parse("val r = Record.of(Pair.of(\"x\", 5));"));
        assertEquals(parse("val r = Record.of(\"x\" := 5);"), parse("val r = Record.of(Pair.of(\"x\", 5));"));
        assertEquals(parse("val Map<string, int> m = Map.of(x := 5);"), parse("val Map<string, int> m = Map.of(Pair.of(\"x\", 5));"));
        assertEquals(parse("val Map<string, int> m = Map.of(\"not an identifier\" := 5);"), parse("val Map<string, int> m = Map.of(Pair.of(\"not an identifier\", 5));"));
    }
    @Test void pairsDoNotChainOrChangeTheirKind() {
        assertEquals(parse("const x := 5;"), parse("const x = x := 5;"));
        assertEquals(parse("const x := 5;"), parse("const x = Pair.of(\"x\", 5);"));
        rejects("val r = Record.of(x := y := 5);", "E_PAIR_CHAIN");
        rejects("const x := y := 5;", "E_PAIR_CHAIN");
        rejects("const x = 1 := 5;", "E_PAIR_KEY");
        rejects("val r = Record.of(x := 1, x := 2);", "duplicate");
        rejects("val r = Record.of(\"not an identifier\" := 5);", "valid static parameter identifier");
        rejects("val Map<string, int> m = Map.of(x := 1, \"x\" := 2);", "duplicate");
        assertEquals(parse("val r = {x := 5};"), parse("val r = {x : 5};"));
        assertThrows(IllegalArgumentException.class, () -> parse("val Map<string, int> m = Map.of_entries(x := 5);"));
    }
}
