package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Real parser admission only; no checked guest or runtime claim. */
final class RecursiveRecordParserTest {
    private static Object parse(String expression) {
        return Parser.parseStrictAtto("pub fnc main(): void { val result = " + expression + "; return; }");
    }
    private static void reject(String expression, String diagnostic) {
        var failure = assertThrows(IllegalArgumentException.class, () -> parse(expression), expression);
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test void nestedRecordSpellingUsesOneAst() {
        assertEquals(parse("(outer = (inner = 42))"), parse("(\"outer\" = (\"inner\" = 42))"));
        assertEquals(parse("record{outer: record{inner: 42}}"), parse("(outer = (inner = 42))"));
        assertEquals(parse("((x = 1), (y = 2))"), parse("((\"x\" = 1), (\"y\" = 2))"));
        assertEquals(parse("(x = (1, 2), y = (3, 4))"), parse("(\"x\" = (1, 2), \"y\" = (3, 4))"));
    }
    @Test void callArgumentsAreNotAssignmentsOrCoalescedRecords() {
        assertEquals(parse("foo((x = 42))"), parse("foo({x: 42})"));
        assertEquals(parse("foo(x: 42)"), parse("foo(x = 42)"));
        assertNotEquals(parse("foo(x = 42)"), parse("foo({x: 42})"));
        assertEquals(parse("foo((x = 1), (y = 2))"), parse("foo({x: 1}, {y: 2})"));
        assertNotEquals(parse("foo((x = 1, y = 2))"), parse("foo({x: 1}, {y: 2})"));
        assertEquals(parse("foo((outer = (inner = 42)))"), parse("foo({outer: {inner: 42}})"));
        assertEquals(parse("foo((x = (1, 2)), 3)"), parse("foo({x: (1, 2)}, 3)"));
        reject("foo(x = 1, {y: 2})", "positional arguments cannot follow named arguments");
        reject("foo(x = y = 42)", "E_RECORD_FIELD");
        reject("foo(x = 1, x: 2)", "duplicate named argument");
        reject("foo(\"x\" = 42)", "assignment target");
    }
    @Test void quotedLabelsAreValidatedAndComparedAfterDecoding() {
        assertEquals(parse("(outer_value2 = 42)"), parse("(\"outer_value2\" = 42)"));
        assertEquals(parse("(x = 42)"), parse("(\"x\" /* comment */ = 42)"));
        for (String label : new String[] {"", "2x", "x-y", "x y", "x ", "x.y", "x/*c*/", "return", "x\\n"}) {
            reject("(\"" + label + "\" = 42)", "E_RECORD_LABEL");
            reject("foo((\"" + label + "\" = 42))", "E_RECORD_LABEL");
        }
        reject("('x' = 42)", "E_RECORD_LABEL");
        reject("foo(('x' = 42))", "E_RECORD_LABEL");
        reject("(\"x\" = 1, x = 2)", "E_DUPLICATE");
        reject("(\"x\" = 1, :x)", "E_DUPLICATE");
        reject("(\"x\" = 1, \"\\u0078\" = 2)", "E_DUPLICATE");
        reject("(\"x\" = 1, \"\\u{78}\" = 2)", "invalid Unicode escape");
    }
    @Test void anonymousColonAndEqualsRecordsPreserveAstAndCallArity() {
        assertEquals(parse("{x : 5, y : 6}"), parse("{x = 5, y = 6}"));
        assertEquals(parse("{x : 5, y = 6,}"), parse("(x : 5, y : 6)"));
        assertEquals(parse("record{x: 5, y: 6}"), parse("{x : 5, y = 6}"));
        assertEquals(parse("foo({x : 5, y : 6})"), parse("foo((x : 5, y = 6))"));
        assertNotEquals(parse("foo(x: 5, y: 6)"), parse("foo({x : 5, y : 6})"));
        assertEquals(parse("{outer : {inner = 42}}"), parse("(outer = (inner : 42))"));
        assertEquals(parse("{...r, bar : true}"), parse("record{...r, bar: true}"));
        assertNotEquals(parse("(1, {x: 2})"), parse("{x: 2}"));
    }
    // Portable call forms only. Existing grouped-Record tests above describe
    // this parser's historical profile; grouped equals/colon call arguments
    // are not ratified as a portable contract by spec #299/#306/#307.
    @Test void explicitBraceRecordCallIsNotNamedArgumentExpansion() {
        assertEquals(parse("foo({x = 4, y = 8})"), parse("foo({x : 4, y : 8})"));
        assertNotEquals(parse("foo(x = 4, y = 8)"), parse("foo({x = 4, y = 8})"));
        assertNotEquals(parse("foo(data = {x = 4, y = 8})"), parse("foo({x = 4, y = 8})"));
        assertEquals(parse("foo(data = {x = 4, y = 8})"), parse("foo(data: {x: 4, y: 8})"));
        reject("foo({x = 4, x = 8})", "E_DUPLICATE");
        reject("foo({x = y = 4})", "E_RECORD_FIELD");
    }

    @Test void anonymousRecordSeparatorsAndDuplicateFieldsFailClosed() {
        reject("{x : 1\ny : 2}", "fields require commas");
        reject("{x = 1\ny = 2}", "fields require commas");
        reject("{x : 1, x = 2}", "E_DUPLICATE");
        reject("{x = 1, 2}", "E_LITERAL_KIND");
        reject("{x = y = 1}", "E_RECORD_FIELD");
        reject("{x : 1; y : 2}", "fields require commas");
        reject("(1, x : 2)", "E_LITERAL_KIND");
        reject("(x : 1, 2)", "E_LITERAL_KIND");
    }
    @Test void inlinePairEntriesProduceTheSameRecordAst() {
        assertEquals(parse("{foo := 40\nbar := 2}"), parse("{foo : 40, bar : 2}"));
        assertEquals(parse("(foo := 40, bar = 2)"), parse("(foo : 40, bar = 2)"));
        assertEquals(parse("(foo : 40, bar := 2)"), parse("{foo = 40, bar : 2}"));
        assertEquals(parse("foo({x := 42})"), parse("foo({x : 42})"));
        assertEquals(parse("{foo := 40\nbar = 2,}"), parse("{foo = 40, bar : 2}"));
    }
    @Test void inlinePairEntriesDoNotAdmitAmbiguousOrDuplicateFields() {
        reject("{foo := 1, foo : 2}", "E_DUPLICATE");
        reject("(foo := 1, foo = 2)", "E_DUPLICATE");
        reject("{foo := 1 bar := 2}", "fields require commas");
        reject("{foo = 1\nbar := 2}", "fields require commas");
        reject("{foo : 1\nbar := 2}", "fields require commas");
        for (String s : new String[] {"{foo : = 1}", "(foo := 1\nbar = 2)"})
            assertThrows(IllegalArgumentException.class, () -> parse(s), s);
    }
    /** Without a record field beside it, `name := value` in parentheses is a pair (pair-literals-and-bindings-v3). */
    @Test void parenthesizedPairsAreGroupsAndTuples() {
        assertEquals(parse("foo := 1"), parse("(foo := 1)"));
        assertEquals(parse("(\"x\" := 42)"), parse("(x := 42)"));
        assertEquals(parse("((foo := 1), (bar := 2))"), parse("(foo := 1, bar := 2)"));
        assertNotEquals(parse("(foo = 1)"), parse("(foo := 1)"));
    }
    @Test void parenthesizedQuotedLabelsAcceptBothSeparators() {
        assertEquals(parse("(\"x\": 42)"), parse("(\"x\" = 42)"));
        assertEquals(parse("(x := 40, \"y\": 2)"), parse("{x: 40, y: 2}"));
        assertEquals(parse("foo((\"x\": (\"y\" = 42)))"), parse("foo({x: {y: 42}})"));
        assertNotEquals(parse("foo(x: 42)"), parse("foo((\"x\": 42))"));
        reject("(\"x\" = 1, \"\\u0078\": 2)", "E_DUPLICATE");
        reject("(\"first name\": 42)", "E_RECORD_LABEL");
        reject("('x': 42)", "E_RECORD_LABEL");
        reject("(\"x\": y = 42)", "E_RECORD_FIELD");
        assertThrows(IllegalArgumentException.class, () -> parse("{\"x\": 42}"));
    }

    @Test void groupingAndTupleArityAreDistinct() {
        assertEquals(parse("(1)"), parse("1"));
        assertNotEquals(parse("(1,)"), parse("(1)"));
        assertNotEquals(parse("((x = 1),)"), parse("(x = 1)"));
        assertEquals(parse("(x = 1,)"), parse("(x = 1)"));
        assertDoesNotThrow(() -> parse("()"));
        reject("(x = 1, 2)", "E_LITERAL_KIND");
        reject("(2, x = 1)", "E_LITERAL_KIND");
        reject("(x = y = 1)", "E_RECORD_FIELD");
    }

    @Test void recordFactoryUsesSameIdentifierDomainAsLiteral() {
        assertEquals(parse("Record.of(alpha: 42)"), parse("{alpha: 42}"));
        assertEquals(parse("Record.of(\"alpha\": 42)"), parse("{alpha: 42}"));
        assertEquals(parse("Record.of(\"alpha\" := 42)"), parse("{alpha: 42}"));
        assertEquals(parse("Record.of(Pair.of(\"alpha\", 42))"), parse("{alpha: 42}"));
        assertEquals(parse("Record.of(alpha: 40, Alpha: 2)"), parse("{alpha: 40, Alpha: 2}"));
        for (String key : new String[] {"", "2x", "x-y", "x y", "x ", "x.y", "x/*c*/", "return", "x\\n"}) {
            reject("Record.of(\"" + key + "\": 42)", "E_RECORD_LABEL");
            reject("Record.of(\"" + key + "\" := 42)", "E_RECORD_LABEL");
            reject("Record.of(Pair.of(\"" + key + "\", 42))", "E_RECORD_LABEL");
        }
        reject("Record.of(return: 42)", "E_RECORD_LABEL");
        reject("Record.of(alpha: 4, \"alpha\": 2)", "duplicate named field");
        reject("Record.of(\"x\" := 4, \"\\u0078\" := 2)", "duplicate named field");
    }

    @Test void recursiveProductsPreserveEachDelimiterLevel() {
        assertEquals(parse("((5, 3), (a = 5), (a: 5))"),
                     parse("((5, 3), {a: 5}, {a: 5})"));
        assertNotEquals(parse("((5, 3), (a = 5), (a: 5))"),
                        parse("((5, 3), {a: 5})"));
        assertNotEquals(parse("((), ())"), parse("()"));
        assertNotEquals(parse("foo(())"), parse("foo()"));
        assertNotEquals(parse("foo(())"), parse("foo(...())"));
    }

    @Test void dottedAndBareRecordsPreserveFieldPunsAndNestedCallArity() {
        assertEquals(parse(".{x: 5}"), parse("{x: 5}"));
        assertEquals(parse(".{:v}"), parse("{v: v}"));
        assertEquals(parse("{v: .{x: 5}}"), parse(".{v: {x: 5}}"));
        assertEquals(parse("log.info(v, {:v}, {:r, :v})"),
                     parse("log.info(v, {v: v}, {r: r, v: v})"));
        assertEquals(parse("log.info(v, .{:v}, .{:r, :v})"),
                     parse("log.info(v, {v: v}, {r: r, v: v})"));
        assertNotEquals(parse("{v: {:v}}"), parse("{v: v}"));
        assertThrows(IllegalArgumentException.class, () -> parse("{v: :v}"));
        reject(".{:v, v: 5}", "E_DUPLICATE");
        reject(".{v: 5, :v}", "E_DUPLICATE");
    }

    @Test void emptyExplicitRecordAndDirectTypedBraceHaveSameAst() {
        assertEquals(Parser.parseStrictAtto("pub fnc main(): void { const Record r = .{}; return; }"),
                     Parser.parseStrictAtto("pub fnc main(): void { const Record r = {}; return; }"));
        assertDoesNotThrow(() -> parse(".{}"));
        reject("{}", "E_LITERAL_KIND");
        reject("log.info({})", "E_LITERAL_KIND");
        assertThrows(IllegalArgumentException.class, () -> parse(". {x: 5}"));
        assertThrows(IllegalArgumentException.class, () -> parse(".{v => 5}"));
    }
}
