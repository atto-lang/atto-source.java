package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.stdlib.CoreLibrarySources;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AttoAllocGenericSourceGuestTest {
    @Test
    void canonicalGenericModulesPackageExactAttoBytes() throws Exception {
        // stdlib/alloc/vec.atto is the shared file alloc/policy/vec. The name alloc/vec is another shared file.
        for (var file : Map.of("box", "box", "policy/vec", "vec", "string", "string").entrySet()) {
            String canonical = "atto.alloc/" + file.getKey();
            assertEquals(Files.readString(Path.of("stdlib", "alloc", file.getValue() + ".atto")),
                    CoreLibrarySources.allocSource(canonical));
            assertEquals(CoreLibrarySources.allocUnitId(canonical),
                    CoreLibrarySources.allocUnitId("alloc/" + file.getKey()));
        }
    }

    /**
     * The receivers are read, but both files copy a {@code T} that nothing says can be copied
     * (atto-spec issue 1383). They are refused before a guest runs.
     */
    @Test
    void copiesOfATypeParameterAreRefusedBeforeTheGuestRuns() throws Exception {
        for (var file : Map.of("box", "E_MOVE_UNPROVEN", "vec", "get_copy requires a proven Copy<int> element").entrySet()) {
            String source = Files.readString(Path.of("stdlib", "alloc", file.getKey() + ".atto"))
                    + "\npub fnc main(): int { return 1; }";
            var refused = assertThrows(IllegalArgumentException.class, () ->
                    OwnershipChecker.check(TypeChecker.check(Parser.parse(source))));
            assertTrue(refused.getMessage().contains(file.getValue()), refused::getMessage);
        }
        Path entry = Path.of("tests", "fixtures", "alloc-collections-source", "positive.atto");
        assertTrue(Files.isRegularFile(entry));
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry, Map.of()));
    }
}
