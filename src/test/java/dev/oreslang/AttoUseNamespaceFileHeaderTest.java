package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.PackageLayout;
import dev.oreslang.parser.Parser;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exact parser/ABI gate for Atto's canonical first-line namespace syntax. */
final class AttoUseNamespaceFileHeaderTest {
    private static final String MAIN =
            "pub routine main(): void { return; }\n";

    @Test void canonicalUseNamespaceHeaderBindsSourceIdentity() {
        var parsed = Parser.parse("use namespace guest;\n" + MAIN);
        assertEquals("guest", parsed.namespace());
        assertEquals(Parser.parse("namespace guest;\n" + MAIN).namespace(),
                parsed.namespace());
    }

    @Test void stillAcceptsLegacyNamespaceHeader() {
        assertEquals("legacy",
                Parser.parse("namespace legacy;\n" + MAIN).namespace());
        assertNull(Parser.parse(MAIN).namespace());
    }

    @Test void canonicalHeaderParticipatesInIncrementalSourceIdentity() {
        var build = new IncrementalCompiler().compile(Map.of(
                "probe.ores", "use namespace guest;\n" + MAIN));
        assertEquals("guest", build.units().get("probe.ores").namespace());
        assertEquals("file:probe.ores", build.units().get("probe.ores").packageId());
    }

    @Test void useIsStillAnOrdinaryCallableIdentifier() {
        assertNotNull(Parser.parse(
                "pub routine use(): void { return; }\n"));
    }

    @Test void fileHeaderIsolatesSiblingProgramsWithoutChangingPackageOrImports() {
        String first = "src/first.atto", second = "src/second.atto";
        String program = "use file namespace;\npub fnc main(): int { return 1; }";
        var inputs = Map.of(first, program, second, program);
        var layout = new PackageLayout(Map.of("src", "suite"));
        var result = new IncrementalCompiler().compile(inputs, Map.of(), layout);
        var one = result.units().get(first);
        var two = result.units().get(second);
        assertEquals("pkg:suite", one.packageId());
        assertEquals(one.packageId(), two.packageId());
        assertNotEquals(one.namespace(), two.namespace());
        assertEquals(2, result.namespaceInterfaces().size());
        String pin = "p_" + "1".repeat(64);
        var pinned = PackageLayout.pinned(Map.of(first, pin, second, pin));
        var marker = Parser.parseStrictAtto(program).namespace();
        assertEquals(one.namespace(), pinned.effectiveNamespace(first, marker));
        assertEquals(two.namespace(), pinned.effectiveNamespace(second, marker));
        assertEquals(1, Parser.parseStrictAtto("use file namespace;\n"
                + "import module math from \"./math.atto\";\n" + MAIN).imports().size());
        assertNotNull(Parser.parseStrictAtto("pub fnc file(): int { return 0; }"));
    }

    @Test void fileNamespaceMustBeAnExactFirstHeader() {
        for (String header : new String[]{"use file namespace", "use file namespace name;",
                "use file namespace(1);", "use file namespace; use namespace alias;",
                "use namespace alias; use file namespace;", "use file namespace; use file namespace;"})
            assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(header + "\n" + MAIN), header);
        assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(MAIN + "use file namespace;"));
    }

    @Test void acceptsDottedNamespaceAndRejectsMissingSemicolon() {
        org.junit.jupiter.api.Assertions.assertEquals("guest.other",
                Parser.parse("use namespace guest.other;\n" + MAIN).namespace());
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("use namespace guest\n" + MAIN));
    }

    @Test void rejectsDuplicateOrLateNamespaceHeaders() {
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("use namespace guest;\n"
                        + "use namespace other;\n" + MAIN));
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("use namespace guest;\n"
                        + "namespace other;\n" + MAIN));
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse(MAIN + "use namespace guest;\n"));
    }

    @Test void rejectsForgedUseHeaderAndMissingName() {
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("use module guest;\n" + MAIN));
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("use namespace;\n" + MAIN));
    }

    @Test void strictAttoNamespaceHeaderIsNotAnOpenImport() {
        var headerOnly = Parser.parseStrictAtto("use namespace storefront;\n" + MAIN);
        assertEquals("storefront", headerOnly.namespace());
        assertTrue(headerOnly.imports().isEmpty(),
                "declaring a source namespace must not implicitly import modules");

        var explicitlyImported = Parser.parseStrictAtto("""
                use namespace storefront;
                import module math from "./math.atto";
                pub routine main(): void { return; }
                """);
        assertEquals("storefront", explicitlyImported.namespace());
        assertEquals(1, explicitlyImported.imports().size(),
                "module lookup requires a separate import declaration");
    }

    @Test void strictAttoSourceGraphKeepsModuleAndNamespaceIdentitiesSeparate() {
        var graph = new java.util.LinkedHashMap<String, String>();
        graph.put("math.atto", """
                use namespace library;
                define module math as
                  pub fnc identity(int value): int { return value; }
                end
                """);
        graph.put("main.atto", """
                use namespace storefront;
                import module math from "./math.atto";
                pub routine main(): void { return; }
                """);

        var built = new IncrementalCompiler().compileStrictAtto(graph);
        assertEquals("library", built.units().get("math.atto").namespace());
        assertEquals("storefront", built.units().get("main.atto").namespace());
        assertEquals("file:math.atto", built.units().get("math.atto").packageId());
        assertEquals("file:main.atto", built.units().get("main.atto").packageId());
    }

    @Test void strictSameNamespaceDoesNotGrantPackageOwnership() {
        var built = new IncrementalCompiler().compileStrictAtto(Map.of(
                "a.atto", "use namespace shared_api;\npub fnc one(): int { return 1; }",
                "b.atto", "use namespace shared_api;\npub fnc two(): int { return 2; }"));
        assertEquals("shared_api", built.units().get("a.atto").namespace());
        assertEquals("shared_api", built.units().get("b.atto").namespace());
        assertEquals("file:a.atto", built.units().get("a.atto").packageId());
        assertEquals("file:b.atto", built.units().get("b.atto").packageId());
        assertNotEquals(built.units().get("a.atto").packageId(), built.units().get("b.atto").packageId());
    }

    @Test void strictAttoRejectsOpenImportSpellingAndLateNamespaceHeader() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto("""
                use namespace storefront;
                use +lib/math;
                pub routine main(): void { return; }
                """));
        assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto("""
                import module math from "./math.atto";
                use namespace storefront;
                pub routine main(): void { return; }
                """));
    }
}
