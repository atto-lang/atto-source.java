package dev.oreslang.compiler;

import dev.oreslang.runtime.OresSymbol;
import org.junit.jupiter.api.Test;
import java.util.HashSet;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

final class ActorMailNominalV3Test {
    @Test
    void tagsAreDistinctForEveryBoundedIdentityTupleAndDomain() {
        var parts = List.of("a", "b", "a:b", "b:c", "a.b", "b.c", "0", "1:a",
                "é", "😀", "a:1", "a/", "at@1", "中");
        var seen = new HashSet<OresSymbol>();
        for (String p : parts) for (String n : parts) for (String e : parts) {
            assertTrue(seen.add(ActorMailNominalV3.type(p, n, e)));
            for (String v : parts) {
                assertTrue(seen.add(ActorMailNominalV3.variant(p, n, e, v)));
            }
        }
        assertEquals(41160, seen.size());
        assertEquals(ActorMailNominalV3.type("p", "n", "E"),
                ActorMailNominalV3.type("p", "n", "E"));
        assertNotEquals(OresSymbol.process("p:n.E"), ActorMailNominalV3.type("p", "n", "E"));
    }

    @Test
    void rejectsNoncanonicalAndOversizedComponents() {
        for (String invalid : List.of("", " ", "e\u0301", "\ud800", "\udc00",
                "\u0000", "\u202e", "a".repeat(257), "a".repeat(1025))) {
            assertThrows(IllegalArgumentException.class,
                    () -> ActorMailNominalV3.type(invalid, "n", "E"));
        }
        assertThrows(IllegalArgumentException.class,
                () -> ActorMailNominalV3.variant("a".repeat(200), "b".repeat(100), "E", "V"));
    }
}
