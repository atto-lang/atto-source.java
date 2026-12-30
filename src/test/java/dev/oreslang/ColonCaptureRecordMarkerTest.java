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
                ":v", "{v: :v}", "(:,)", "{:v,v:1}", "(:, :v, v:1)", "(:,v,:v)", "(:,42)", "(:,v.x)",
                "{:v, \"key\" => 1}", ".{v := 1}"
        }) assertThrows(IllegalArgumentException.class, () -> parse(expr), expr);
        // In a call, `:v` is the named-argument pun, not a record fragment.
        assertDoesNotThrow(() -> parse("f(:v)"));
    }

    @Test void committedRecordCannotFallBackToTupleOrMap() {
        for (String expr : new String[] {"(:v,v)", "(:v,r)", "{:v,r}", ".{:v,r}",
                "{outer:(:v,r)}", "f((:v,r))", "(:,v,:v)"}) {
            assertThrows(IllegalArgumentException.class, () -> parse(expr), expr);
        }
        assertEquals(parse("(:,v,r)"), parse("(:v,:r)"));
        assertEquals(parse("(:, :v,r)"), parse("{v:v,r:r}"));
        assertNotEquals(parse("(v)"), parse("(:v)"));
    }

    @Test void staticQuotedAndComputedLiteralLabelsAgree() {
        assertEquals(parse(".{foo=42}"), parse(".{`foo`=42}"));
        assertEquals(parse(".{foo=42}"), parse("(:, 'foo'=42)"));
        assertEquals(parse(".{foo=42}"), parse(".{[\"foo\"]=42}"));
        assertEquals(parse(".{foo=42}"), parse("(:, [\"f\"+\"oo\"]=42)"));
        assertEquals(parse(".{foo=42}"), parse(".{`${\"foo\"}`=42}"));
        assertEquals(parse(".{`foo bar`=42}"), parse(".{[\"foo\"+\" bar\"]=42}"));
        assertEquals(parse(".{`a\"b'c`=42}"), parse(".{[\"a\\\"b'c\"]=42}"));
    }

    @Test void ordinaryStrictTemplatesStillFailClosed() {
        assertThrows(IllegalArgumentException.class, () -> parse("`foo`"));
        assertThrows(IllegalArgumentException.class, () -> parse(".{x: `foo`}"));
        assertThrows(IllegalArgumentException.class, () -> parse(".{`${call()}`=1}"));
    }

    @Test void computedLiteralKeysRejectDuplicatesAndUnprovenBindings() {
        for (String expr : new String[] {
                ".{`foo`=1,[\"foo\"]=2}",
                ".{[\"f\"+\"oo\"]=1,foo=2}",
                "(:, [\"foo-bar\"]=1)",
                ".{[foo]=1}",
                ".{`${foo}`=1}",
                ".{[42]=1}",
                ".{[\"foo\"]:1}"
        }) assertThrows(IllegalArgumentException.class, () -> parse(expr), expr);
    }
}
