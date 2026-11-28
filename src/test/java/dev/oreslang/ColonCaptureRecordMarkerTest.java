package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Production parser only; no guest lowering or ownership proof. */
final class ColonCaptureRecordMarkerTest {
    private static Object parse(String expr) {
        return Parser.parseStrictAtto("pub fnc main(): void { val result = " + expr + "; return; }");
    }

    @Test void captureIsOneWholeNamedFieldAtEachNestingLevel() {
        assertEquals(parse("{v: v}"), parse("{:v}"));
        assertEquals(parse("{v: v}"), parse("(:v)"));
        assertEquals(parse("{v: v}"), parse(".{:v}"));
        assertEquals(parse("{v: v}"), parse("(:, :v)"));
        assertEquals(parse("{v: v}"), parse("(:, v)"));
        assertEquals(parse("{v:v,r:r}"), parse("(:, v,:r)"));
        assertNotEquals(parse("(v)"), parse("(:,v)"));
        assertEquals(parse("{v: {:v}}"), parse("{v: (:v)}"));
        assertNotEquals(parse("{v: v}"), parse("{v: {:v}}"));
        assertEquals(parse("log.info(v, {v:v}, {r:r,v:v})"),
                     parse("log.info(v, {:v}, {:r,:v})"));
        assertNotEquals(parse("log.info(v, {:v})"), parse("log.info(v, v)"));
    }

    @Test void explicitEmptyAndTypedEmptyAgree() {
        assertEquals(parse(".{}"), parse("(:)"));
        assertEquals(
                Parser.parseStrictAtto("pub fnc main(): void { const Record r = {}; return; }"),
                Parser.parseStrictAtto("pub fnc main(): void { const Record r = .{}; return; }"));
        assertNotEquals(parse("(:)"), parse("()"));
    }

    @Test void fragmentsAndDuplicateFieldsFailClosed() {
        for (String expr : new String[] {
                ":v", "{v: :v}", "(:,)", "f(:v)", "{:v,v:1}", "(:, :v, v:1)", "(:,v,:v)", "(:,42)", "(:,v.x)",
                "{:v, \"key\" => 1}", ".{v := 1}"
        }) assertThrows(IllegalArgumentException.class, () -> parse(expr), expr);
    }
}
