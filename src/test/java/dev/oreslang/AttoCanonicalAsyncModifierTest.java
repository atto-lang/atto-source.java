package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit canonical parser profile; legacy migration parser remains distinct. */
final class AttoCanonicalAsyncModifierTest {
    private static final String BODY = "fnc answer(): int { return 42; }";
    @Test void legacyModifierRejectedInStrictAndVersionedCanonicalProfiles() {
        for (String source : List.of("async " + BODY, "pub async " + BODY,
                "async pub " + BODY)) {
            var strict = assertThrows(IllegalArgumentException.class,
                    () -> Parser.parseStrictAtto(source));
            assertTrue(strict.getMessage().contains("E_LEGACY_ASYNC"), strict.getMessage());
            for (int version : List.of(1,2)) {
                var error = assertThrows(IllegalArgumentException.class,
                        () -> Parser.parseVersionedAtto(source,version));
                assertTrue(error.getMessage().contains("E_LEGACY_ASYNC"), error.getMessage());
            }
        }
    }
    @Test void canonicalAliasesStillProduceTheSuspensionEffect() {
        for (String marker : List.of("susp","suspends","⧖","∂")) {
            String source = marker + " " + BODY;
            var strict = assertInstanceOf(Ast.FunctionDecl.class,
                    Parser.parseStrictAtto(source).modules().getFirst().declarations().getFirst());
            assertTrue(strict.suspends());
            assertFalse(strict.async());
            for (int version : List.of(1,2)) {
                var fn = assertInstanceOf(Ast.FunctionDecl.class,
                        Parser.parseVersionedAtto(source,version).modules().getFirst().declarations().getFirst());
                assertTrue(fn.suspends());
                assertFalse(fn.async());
            }
        }
    }
    @Test void unversionedMigrationRetainsLegacyEffectIdentity() {
        var old = assertInstanceOf(Ast.FunctionDecl.class,
                Parser.parse("async " + BODY).modules().getFirst().declarations().getFirst());
        assertTrue(old.async());
        assertFalse(old.suspends());
    }
}
