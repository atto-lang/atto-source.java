package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

/** The last element of an array can have a comma after it, as atto-spec language/inline-collection-literals-v1.md says. */
class TrailingCommaInArraysTest {
    private static Ast.Program main(String array) { return Parser.parse("pub fnc main(): int { val a = " + array + "; return 0; }"); }

    @Test
    void oneCommaAfterTheLastElementChangesNothing() {
        assertEquals(main("[1, 2]"), main("[1, 2,]"));
        assertEquals(main("[[1], [2]]"), main("[[1,], [2],]"));
        assertEquals(main("arr[1]"), main("arr[1,]"));
    }

    @Test
    void otherCommasAreStillErrors() {
        for (String array : new String[] {"[,]", "[1,,]", "[1,,2]", "[,1]", "arr[,]"})
            assertThrows(RuntimeException.class, () -> main(array), array);
    }
}
