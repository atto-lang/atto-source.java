package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RecordKeyScopeParityTest {
    private static Object parse(String expression) {
        return Parser.parseStrictAtto("pub fnc main(): void { val result = " + expression + "; return; }");
    }

    @Test void duplicateTrackingIsLocalToEachRecord() {
        assertEquals(parse("{x: {x: 1}, y: {x: 2}}"),
                     parse("(\"x\": (\"x\": 1), \"y\": (\"x\": 2))"));
        assertThrows(IllegalArgumentException.class, () -> parse("{x: {x: 1, x: 2}}"));
        assertThrows(IllegalArgumentException.class, () -> parse("(\"x\": 1, \"\\u0078\": 2)"));
    }

    @Test void decodedKeysPreserveCaseAndWhitespace() {
        assertDoesNotThrow(() -> parse("(\"x\": 1, \"X\": 2, \"x y\": 3)"));
        assertNotEquals(parse("(\"x\": 1)"), parse("(\"X\": 1)"));
        assertNotEquals(parse("(\"x\": 1)"), parse("(\"x \": 1)"));
    }

    @Test void nestedProductsPreserveArgumentBoundaries() {
        assertEquals(parse("foo({x: {x: 1}}, {x: 2})"),
                     parse("foo((\"x\": (\"x\": 1)), (\"x\": 2))"));
        assertNotEquals(parse("foo((\"x\": 1, \"y\": 2))"),
                        parse("foo((\"x\": 1), (\"y\": 2))"));
        assertNotEquals(parse("foo((:))"), parse("foo(())"));
    }
}
