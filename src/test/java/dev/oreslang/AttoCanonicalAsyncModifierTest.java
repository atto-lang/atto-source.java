package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** `async` is a source alias of `susp` in every parser profile (atto-spec decision 2026-12-31). */
final class AttoCanonicalAsyncModifierTest {
    private static final String BODY = "fnc answer(): int { return 42; }";
    @Test void asyncCannotBeCombinedWithAnotherSuspensionMarker() {
        for (String markers : List.of("async susp", "susp async", "async suspends", "suspends async", "async async", "async ⧖")) {
            String source = markers + " " + BODY;
            for (Runnable parse : List.<Runnable>of(() -> Parser.parse(source), () -> Parser.parseStrictAtto(source),
                    () -> Parser.parseVersionedAtto(source, 1), () -> Parser.parseVersionedAtto(source, 2))) {
                var error = assertThrows(IllegalArgumentException.class, parse::run, markers);
                assertTrue(error.getMessage().contains("duplicate"), error.getMessage());
            }
        }
    }
    @Test void canonicalAliasesStillProduceTheSuspensionEffect() {
        for (String marker : List.of("susp","suspends","async","⧖","∂")) {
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
    @Test void unversionedParserUsesTheSameMeaning() {
        var fn = assertInstanceOf(Ast.FunctionDecl.class,
                Parser.parse("async " + BODY).modules().getFirst().declarations().getFirst());
        assertTrue(fn.suspends());
        assertFalse(fn.async());
    }
}
