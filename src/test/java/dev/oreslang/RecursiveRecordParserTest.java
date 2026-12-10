package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Production parser admission only; no checked guest or runtime claim. */
final class RecursiveRecordParserTest {
    private static Object parse(String expression) {
        return Parser.parseStrictAtto("pub fnc main(): void { val result = " + expression + "; return; }");
    }
    private static Object typed(String expression) {
        return Parser.parseStrictAtto("pub fnc main(): void { const Record result = " + expression + "; return; }");
    }
    private static void reject(String expression, String diagnostic) {
        var failure = assertThrows(IllegalArgumentException.class, () -> parse(expression), expression);
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test void nestedRecordSpellingUsesOneAst() {
        assertEquals(parse("{outer: {inner: 42}}"), parse("(\"outer\": (\"inner\": 42))"));
        assertEquals(parse("record{outer: record{inner: 42}}"), parse("(\"outer\": (\"inner\": 42))"));
        assertEquals(parse("({x: 1}, {y: 2})"), parse("((\"x\": 1), (\"y\": 2))"));
        assertEquals(parse("{x: (1, 2), y: (3, 4)}"), parse("(\"x\": (1, 2), \"y\": (3, 4))"));
        assertEquals(parse("{x: [1,2,3]}"), parse("(\"x\": [1,2,3])"));
        assertEquals(parse("{x: [{a:1},{b:2},{c:3}]}"), parse("(\"x\": [{a:1},(\"b\":2),{c:3}])"));
    }
    @Test void callArgumentsAreNotAssignmentsOrCoalescedRecords() {
        assertEquals(parse("foo({x: 42})"), parse("foo((\"x\": 42))"));
        assertEquals(parse("foo(x: 42)"), parse("foo(x = 42)"));
        assertNotEquals(parse("foo(x = 42)"), parse("foo((\"x\": 42))"));
        assertNotEquals(parse("foo((\"x\": 1, \"y\": 2))"), parse("foo((\"x\": 1), (\"y\": 2))"));
        assertEquals(parse("foo({outer: {inner: 42}})"), parse("foo((\"outer\": (\"inner\": 42)))"));
        assertEquals(parse("foo({x: (1, 2)}, 3)"), parse("foo((\"x\": (1, 2)), 3)"));
        // Existing direct quoted named-argument grammar is separate.
        reject("foo(x = 1, \"y\" = 2)", "positional arguments cannot follow named arguments");
        reject("foo(x = y = 42)", "E_RECORD_FIELD");
    }
    @Test void quotedLabelsAreValidatedAndComparedAfterDecoding() {
        assertEquals(parse("{outer_value2: 42}"), parse("(\"outer_value2\": 42)"));
        assertEquals(parse("{x: 42}"), parse("(\"x\" /* comment */ : 42)"));
        for (String label : new String[] {"2x", "x-y", "x y", "x ", "x.y", "x/*c*/", "return"}) {
            assertDoesNotThrow(() -> parse("(\"" + label + "\": 42)"));
            // Direct quoted equals argument keeps its existing identifier domain.
            reject("foo(\"" + label + "\" = 42)", "E_RECORD_LABEL");
        }
        reject("(\"\": 42)", "E_RECORD_LABEL");
        reject("(\"x\\n\": 42)", "E_RECORD_LABEL");
        reject("('x': 42)", "E_RECORD_LABEL");
        reject("foo('x' = 42)", "E_RECORD_LABEL");
        reject("(\"x\": 1, x: 2)", "E_RECORD_LABEL");
        reject("(\"x\": 1, :x)", "E_DUPLICATE");
        reject("(\"x\": 1, \"\\u0078\": 2)", "E_DUPLICATE");
        reject("(\"x\": 1, \"\\u{78}\": 2)", "invalid Unicode escape");
        reject("{\"x\": 42}", "E_RECORD_LABEL");
        reject("{\"x\" = 42}", "E_RECORD_LABEL");
        reject("record{\"x\": 42}", "E_RECORD_LABEL");
    }
    @Test void anonymousColonAndEqualsRecordsPreserveAstAndCallArity() {
        assertEquals(parse("{x : 5, y : 6}"), parse("{x = 5, y = 6}"));
        assertEquals(parse("{x : 5, y = 6,}"), parse("(\"x\" : 5, \"y\" : 6)"));
        assertEquals(parse("record{x: 5, y: 6}"), parse("{x : 5, y : 6}"));
        assertEquals(parse("foo({x : 5, y : 6})"), parse("foo((\"x\" : 5, \"y\" : 6))"));
        assertNotEquals(parse("foo(x: 5, y: 6)"), parse("foo({x : 5, y : 6})"));
        assertEquals(parse("{outer : {inner = 42}}"), parse("(\"outer\": (\"inner\": 42))"));
        assertEquals(parse("{...r, bar : true}"), parse("record{...r, bar: true}"));
        assertNotEquals(parse("(1, {x: 2})"), parse("{x: 2}"));
    }
    @Test void anonymousRecordSeparatorsAndDuplicateFieldsFailClosed() {
        reject("{x : 1\ny : 2}", "fields require commas");
        reject("{x = 1\ny = 2}", "fields require commas");
        reject("{x : 1, x = 2}", "E_DUPLICATE");
        reject("{x = 1, 2}", "E_LITERAL_KIND");
        reject("{x = y = 1}", "E_RECORD_FIELD");
        reject("{x : 1; y : 2}", "fields require commas");
        reject("(1, \"x\" : 2)", "E_LITERAL_KIND");
        reject("(\"x\" : 1, 2)", "E_LITERAL_KIND");
        reject("{x:1,\"y\":2}", "E_RECORD_LABEL");
        reject("{x:[(\"a\":1,b:2)]}", "E_RECORD_LABEL");
    }
    @Test void inlinePairEntriesProduceTheSameRecordAst() {
        assertEquals(parse("{foo := 40\nbar := 2}"), parse("{foo : 40, bar : 2}"));
        assertEquals(parse("(\"foo\": 40, \"bar\": 2)"), parse("{foo := 40, bar = 2}"));
        assertEquals(parse("foo({x := 42})"), parse("foo({x : 42})"));
        assertEquals(parse("{foo := 40\nbar = 2,}"), parse("{foo = 40, bar : 2}"));
    }
    @Test void inlinePairEntriesDoNotAdmitAmbiguousOrDuplicateFields() {
        reject("{foo := 1, foo : 2}", "E_DUPLICATE");
        reject("{foo := 1 bar := 2}", "fields require commas");
        reject("{foo = 1\nbar := 2}", "fields require commas");
        reject("{foo : 1\nbar := 2}", "fields require commas");
        for (String s : new String[] {"(foo := 1)", "(foo := 1, bar := 2)", "(foo := (bar = 1), baz := 2)", "{foo : = 1}", "(foo := 1\nbar = 2)", "(\"foo\" := 1)", "(foo := 1, \"bar\": 2)"})
            assertThrows(IllegalArgumentException.class, () -> parse(s), s);
    }
    @Test void quotedDynRecordSeparatorsAreEquivalentInParserSlice() {
        assertEquals(parse("(\"name\" = \"Alice\", \"age\" = 30)"),
                     parse("(\"name\": \"Alice\", \"age\": 30)"));
        assertEquals(parse("(\"first name\" = 42, \"age\": 30)"),
                     parse("(\"first name\": 42, \"age\" = 30)"));
        assertEquals(parse("{x: (\"a\" = 42)}"), parse("{x: (\"a\": 42)}"));
        assertEquals(parse("(\"user profile\" = {age: 42})"), parse("(\"user profile\": {age: 42})"));
        assertEquals(parse("foo((\"x\" = 42, \"y\": 1))"), parse("foo((\"x\": 42, \"y\" = 1))"));
        assertNotEquals(parse("foo(x = 42, y = 1)"), parse("foo((\"x\" = 42, \"y\" = 1))"));
        reject("(\"name\" = \"Alice\", age = 30)", "E_RECORD_LABEL");
        reject("(\"x\" = 1, \"x\": 2)", "E_DUPLICATE");
        reject("(\"x\" = 1, \"\\u0078\": 2)", "E_DUPLICATE");
        reject("(\"x\" := 1)", "expected ':' or '='");
        reject("(\"x\" = y = 1)", "E_RECORD_FIELD");
    }
    @Test void groupingAndTupleArityAreDistinct() {
        assertEquals(parse("(1)"), parse("1"));
        assertNotEquals(parse("(1,)"), parse("(1)"));
        assertNotEquals(parse("((\"x\": 1),)"), parse("(\"x\": 1)"));
        assertEquals(parse("(\"x\": 1,)"), parse("(\"x\": 1)"));
        assertDoesNotThrow(() -> parse("()"));
        assertEquals(typed("()"), typed("{}"));
        reject("(\"x\": 1, 2)", "E_LITERAL_KIND");
        reject("(2, \"x\": 1)", "E_LITERAL_KIND");
        reject("(\"x\": y = 1)", "E_RECORD_FIELD");
    }

    @Test void recordCaptureDesugarsWithoutFlatteningOrChangingCallArity() {
        assertEquals(parse("{:v}"), parse("{v:v}"));
        assertEquals(parse(".{:v}"), parse("{v:v}"));
        assertEquals(parse(".{x:5}"), parse("{x:5}"));
        assertEquals(typed(".{}"), typed("{}"));
        assertEquals(parse("{v:.{x:5}}"), parse("{v:{x:5}}"));
        assertThrows(IllegalArgumentException.class, () -> parse(".{\"x\" => 5}"));
        assertEquals(parse("{:r,:v}"), parse("{r:r,v:v}"));
        assertEquals(parse("{v:{:v}}"), parse("{v:{v:v}}"));
        assertEquals(parse("(:v)"), parse("(\"v\":v)"));
        assertEquals(parse("{v:(:v)}"), parse("{v:(\"v\":v)}"));
        assertEquals(parse("log.info(v,{:v},{:r,:v})"),
                     parse("log.info(v,{v:v},{r:r,v:v})"));
        assertNotEquals(parse("{:v}"), parse("v"));
        assertNotEquals(parse("{v:{:v}}"), parse("{:v}"));
        for (String expr : new String[]{":v","{v: :v}","{v:{:v,:v}}",
                "{:v,v:5}","(:v,\"v\":5)","{:v,\"x\":5}"}) {
            assertThrows(IllegalArgumentException.class, () -> parse(expr), expr);
        }
    }

    @Test void normalizedRecordMarkerSharesAstWithInferredFields() {
        Object expected = parse("(name: \"Alice\", age: 30)");
        for (String expression : new String[]{
                "(:,name: \"Alice\",age:30)",
                "(name = \"Alice\",age = 30)",
                "(:,name = \"Alice\",age = 30)",
                "(name: \"Alice\",age = 30)"}) {
            assertEquals(expected, parse(expression), expression);
        }
        assertEquals(parse("(:,name,age)"), parse("(:, :name,:age)"));
        assertEquals(parse("(:,name,age)"), parse("(name:name,age=age)"));
        assertEquals(parse("(:,inner:(:,x:42))"), parse("(inner:(x:42))"));
        assertEquals(typed("(:)"), typed("{}"));
        assertNotEquals(parse("(:)"), parse("()"));
        assertEquals(parse("foo((:,x:42),(:))"), parse("foo((x:42),(:))"));
        assertNotEquals(parse("foo((:,x:42))"), parse("foo(x:42)"));
    }

    @Test void normalizedRecordMarkerRejectsAmbiguousItems() {
        for (String expression : new String[]{"(:,)", "(:,42)", "(:,x,x:2)",
                "(:,x,:x)", "(:,x:1,x=2)", "(:,x:1,2)", "(:,\"first name\"=1)",
                "(x:1,2)", "(:,x: :x)"}) {
            assertThrows(IllegalArgumentException.class, () -> parse(expression), expression);
        }
    }
}
