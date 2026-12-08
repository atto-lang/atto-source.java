package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Current-main semantic recovery of historical namespace/module separation #507. */
final class NamespaceSeparation507Test {
    private static final String MAIN = "pub routine main(): void { return; }\n";

    @Test void dottedNamespaceIsMetadataNotAnImport() {
        for (String header : new String[]{"namespace a.b;", "use namespace a.b;"}) {
            var p = Parser.parseStrictAtto(header + "\n" + MAIN);
            assertEquals("a.b", p.namespace());
            assertTrue(p.imports().isEmpty());
        }
    }

    @Test void defaultNamespaceDepthIsBoundedAndDoesNotImport() {
        for (int depth = 1; depth <= 32; depth++) {
            var p = Parser.parseStrictAtto("use default namespace(" + depth + ");\n" + MAIN);
            assertEquals(Parser.DERIVED_NAMESPACE_PREFIX + depth, p.namespace());
            assertTrue(p.imports().isEmpty());
        }
        assertEquals(Parser.DERIVED_NAMESPACE_PREFIX + "1",
                Parser.parseStrictAtto("use default namespace;\n" + MAIN).namespace());
        for (String depth : new String[]{"0", "33", "2147483648"}) {
            assertThrows(IllegalArgumentException.class, () ->
                Parser.parseStrictAtto("use default namespace(" + depth + ");\n" + MAIN));
        }
    }

    @Test void explicitModuleImportIsIndependentOfNamespaceHeader() {
        var p = Parser.parseStrictAtto("use namespace a.b;\nimport module math from \"./math.atto\";\n" + MAIN);
        assertEquals("a.b", p.namespace());
        assertEquals(1, p.imports().size());
    }

    @Test void lateAndReservedHeaderFormsAreRejected() {
        for (String source : new String[]{
                MAIN + "namespace late;",
                "use namespace a;\nuse namespace b;\n" + MAIN,
                "use namespace __root__;\n" + MAIN,
                "use namespace a.__root__;\n" + MAIN,
                "pub routine main(): void { namespace hidden; return; }"}) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(source));
        }
    }
}
