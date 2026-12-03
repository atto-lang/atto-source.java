package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PublicIteratorMethodVisibilityTest {
    private static Ast.ClassDecl parseClass(String member) {
        var program = Parser.parse("define class Bag as\n" + member + "\nend");
        return assertInstanceOf(Ast.ClassDecl.class,
                program.modules().getFirst().declarations().getFirst());
    }

    @Test void publicIteratorNamesRemainPublicMethods() {
        for (String name : new String[]{"iterator", "asyncIterator"}) {
            for (String prefix : new String[]{"pub ", "pub", "pub mtd ", "mtd pub "}) {
                var klass = parseClass(prefix + "[Symbol." + name + "](): int { return 1; }");
                assertEquals(1, klass.methods().size());
                var method = klass.methods().getFirst();
                assertEquals("Symbol." + name, method.name());
                assertEquals(Ast.Visibility.PUBLIC, method.visibility());
                assertFalse(method.isStatic());
            }
        }
    }

    @Test void privateIteratorDoesNotAcquirePublicVisibility() {
        for (String prefix : new String[]{"", "private "}) {
            var method = parseClass(prefix + "[Symbol.iterator](): int { return 1; }")
                    .methods().getFirst();
            assertEquals(Ast.Visibility.PRIVATE, method.visibility());
        }
    }

    @Test void packageQualifierCannotBecomePublic() {
        for (String member : new String[]{
                "pub[pkg] fnc hidden(): int { return 1; }",
                "pub [pkg] hidden(): int { return 1; }",
                "pub[pkg] const int value = 1;",
                "pub[Symbol.iterator] hidden(): int { return 1; }",
                "pub[Symbol.asyncIterator] const int value = 1;",
                "pub[pkg] [Symbol.iterator](): int { return 1; }",
                "pub [Other.iterator](): int { return 1; }",
                "pub [Symbol.iterator.extra](): int { return 1; }",
                "pub [Symbol.iterator(): int { return 1; }"
        }) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> parseClass(member), member);
            assertTrue(failure.getMessage().contains("E_PKG_VISIBILITY_UNSUPPORTED"),
                    failure.getMessage());
        }
    }

    @Test void nonMemberDeclarationDoesNotAcquireException() {
        for (String source : new String[]{
                "pub[pkg] fnc hidden(): int { return 1; }",
                "pub [Symbol.iterator](): int { return 1; }",
                "define module example as pub[pkg] fnc hidden(): int { return 1; } end"
        }) {
            var failure = assertThrows(IllegalArgumentException.class, () -> Parser.parse(source));
            assertTrue(failure.getMessage().contains("E_PKG_VISIBILITY_UNSUPPORTED"),
                    failure.getMessage());
        }
    }

    @Test void duplicateVisibilityStillRejects() {
        for (String prefix : new String[]{"pub pub ", "private pub ", "pub mtd private "}) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> parseClass(prefix + "[Symbol.iterator](): int { return 1; }"));
            assertTrue(failure.getMessage().contains("duplicate/conflicting visibility modifier"),
                    failure.getMessage());
        }
    }
}
