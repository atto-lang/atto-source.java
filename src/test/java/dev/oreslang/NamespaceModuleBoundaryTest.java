package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class NamespaceModuleBoundaryTest {

    @Test
    void namespaceIsSourceMetadataAndNamedModuleRemainsLinkable() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("provider.ores", """
                namespace source_api;
                define module math as
                  pub fnc add(int value): int { return value + 1; }
                end
                """);
        sources.put("consumer.ores", """
                namespace client;
                import module math from "./provider.ores";
                pub routine main(): void { return; }
                """);

        var build = new IncrementalCompiler().compile(sources);
        assertEquals("source_api", build.units().get("provider.ores").namespace());
        assertEquals("file:provider.ores", build.units().get("provider.ores").packageId());
        assertEquals("file:consumer.ores", build.units().get("consumer.ores").packageId());
        assertEquals("client", build.units().get("consumer.ores").namespace());
    }

    @Test
    void syntheticFileRootCannotBeSelectedAsAnImportedModule() {
        Map<String, String> sources = Map.of(
                "provider.ores", """
                        namespace source_api;
                        pub fnc public_function(): int { return 42; }
                        """,
                "consumer.ores", """
                        import module __root__ from "./provider.ores";
                        pub routine main(): void { return; }
                        """);

        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> new IncrementalCompiler().compile(sources));
        assertTrue(failure.getMessage().contains("reserved for file-root declarations"),
                failure::getMessage);
    }

    @Test
    void userCannotDefineSyntheticRootModule() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> Parser.parse("""
                        define module __root__ as
                          pub fnc x(): int { return 1; }
                        end
                        """));
        assertTrue(failure.getMessage().contains("reserved for file-root declarations"),
                failure::getMessage);
    }

    @Test
    void userCannotDeclareReservedRootNamespaceOrImportAlias() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                namespace __root__;
                pub fnc answer(): int { return 42; }
                """));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                import * as __root__ from "./provider.ores";
                pub fnc answer(): int { return 42; }
                """));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                import module math as __root__ from "./provider.ores";
                pub fnc answer(): int { return 42; }
                """));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                import module * as __root__ from "./provider.ores";
                pub fnc answer(): int { return 42; }
                """));
    }

    @Test
    void namespacesAreDottedAndAppearOnlyBeforeImportsAndDeclarations() {
        // Namespace names use '.' separators; '/' belongs to import paths.
        assertEquals("org.lib", Parser.parse("""
                namespace org.lib;
                pub routine main(): void { return; }
                """).namespace());
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                pub routine main(): void { return; }
                namespace later;
                """));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                namespace one;
                namespace two;
                pub routine main(): void { return; }
                """));

        TypeChecker.check(Parser.parse("""
                namespace public_api;
                define module math as
                  pub type Number = int;
                  pub fnc add(int a, int b): int { return a + b; }
                end
                """));
    }
}
