package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Executable historical RouteContract integration, using deterministic local
 * equivalents of the original dummy-app sources. The independently pinned
 * public contract is tested by SharedRouteContractInteropTest.
 * No external directory or old linker implementation is used.
 */
final class OreslangStackRouteIntegrationTest {
    @TempDir Path temp;

    private static final String CONTRACT = """
            pub define contract RouteContract as
              fnc get(String request) => String;
              fnc post(String request) => String;
            end
            """;

    private static final String ROUTE = """
            // @ores-route GET / get
            // @ores-route POST / post
            import contract RouteContract from "../../contracts/RouteContract.ores";
            import module handlers from "./handlers.ores";

            define module Route conforms RouteContract as
              pub fnc get(String request) : String { return handlers.get(request); }
              pub fnc post(String request) : String { return handlers.post(request); }
            end
            """;

    private static final String HANDLERS = """
            define module handlers as
              pub fnc get(String request) : String { return "hello"; }
              pub fnc post(String request) : String { return "hello"; }
            end
            """;

    private Path writeSources(String contract, String route, String handlers) throws Exception {
        Path src = temp.resolve("src");
        Files.createDirectories(src.resolve("contracts"));
        Files.createDirectories(src.resolve("routes/rest"));
        Files.writeString(src.resolve("contracts/RouteContract.ores"), contract);
        Files.writeString(src.resolve("routes/rest/route.ores"), route);
        Files.writeString(src.resolve("routes/rest/handlers.ores"), handlers);
        Path main = src.resolve("main.ores");
        Files.writeString(main, """
                import module Route from "./routes/rest/route.ores";

                pub routine main(): void {
                  stdio.stdout.write(Route.get("first"));
                  stdio.stdout.write("|");
                  stdio.stdout.write(Route.post("second"));
                  return;
                }
                """);
        return main;
    }

    @Test
    void realCompilerAndJitExecuteImportedGetPostContract() throws Exception {
        Path main = writeSources(
                CONTRACT, ROUTE, HANDLERS);
        var build = LinkedProgramRunner.validate(main);
        assertEquals(4, build.units().size(), "all four real Oreslang compilation units must link");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        var executed = LinkedProgramRunner.run(
                main,
                IsolatePolicy.developer(),
                ExecutionProfile.serverJit(),
                Set.of(),
                Map.of(),
                out,
                err);
        assertEquals(4, executed.units().size());
        assertEquals("hello|hello", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void distinctRouteCallsPreserveArgumentsAndDispatch() throws Exception {
        String handlers = HANDLERS.replace("return \"hello\";", "return request;");
        Path main = writeSources(CONTRACT, ROUTE, handlers);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), Set.of(), Map.of(), out, new ByteArrayOutputStream());
        assertEquals("first|second", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void rejectsIncorrectContractArrowsAndLegacyConformsTo() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                CONTRACT.replace("=> String;", "-> String;")));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                ROUTE.replace("conforms RouteContract", "conforms to RouteContract")));
    }

    @Test
    void privateImportedContractIsRejectedByRealLinker() throws Exception {
        Path main = writeSources(
                CONTRACT.replace("pub define contract RouteContract as", "define contract RouteContract as"),
                ROUTE, HANDLERS);
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class, () -> LinkedProgramRunner.validate(main));
        assertTrue(error.getMessage().contains("exported") || error.getMessage().contains("private"), error.getMessage());
    }

    @Test
    void importedContractDoesNotAllowInvalidMethodSignature() throws Exception {
        String bad = ROUTE.replace(
                "pub fnc post(String request) : String { return handlers.post(request); }",
                "pub fnc post(int request) : String { return \"wrong\"; }");
        assertNotEquals(ROUTE, bad, "negative fixture must actually change the signature");
        Path main = writeSources(CONTRACT, bad, HANDLERS);
        // Keep the imported unit reachable, but do not let a mismatched
        // caller argument mask a missing module-conformance diagnostic.
        Files.writeString(main, """
                import module Route from "./routes/rest/route.ores";
                pub routine main(): void { return; }
                """);
        var failure = assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(main));
        assertTrue(failure.getMessage().contains("does not conform"), failure::getMessage);
    }

    @Test
    void generatedPublicClientContractImportsAndRunsAcrossFiles() throws Exception {
        Path src = temp.resolve("client");
        Files.createDirectories(src.resolve("contracts"));
        Files.createDirectories(src.resolve("clients"));
        Files.writeString(src.resolve("contracts/ClientContract.ores"), """
                // Same public form emitted by the ORESoftware ores-clients-core renderer.
                pub define contract ClientContract as
                  fnc get_status(String request_id) => String;
                end
                """);
        Files.writeString(src.resolve("clients/client.ores"), """
                import contract ClientContract from "../contracts/ClientContract.ores";
                define module client conforms ClientContract as
                  pub fnc get_status(String request_id): String { return request_id; }
                end
                """);
        Path main = src.resolve("main.ores");
        Files.writeString(main, """
                import module client from "./clients/client.ores";
                pub routine main(): void {
                  stdio.stdout.write(client.get_status("ready"));
                  return;
                }
                """);
        var build = LinkedProgramRunner.validate(main);
        assertEquals(3, build.units().size());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(
                main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        assertEquals("ready", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void currentOneShotPrecheckedLeaseRejectsMismatchesAndNestedScopes() {
        String program = "pub routine main(): void { return; }";
        String path = "/virtual/correct.ores";
        var checked = dev.oreslang.compiler.OresCompiler.parseAndTypeCheck(program);
        assertNull(OresLanguage.consumePrecheckedProgram(path, program));
        try (var scope = OresLanguage.openPrecheckedProgram(path, program, checked)) {
            assertThrows(IllegalStateException.class, () ->
                    OresLanguage.openPrecheckedProgram(path, program, checked));
            assertThrows(IllegalStateException.class, () ->
                    OresLanguage.consumePrecheckedProgram("/virtual/wrong.ores", program));
            assertThrows(IllegalStateException.class, () ->
                    OresLanguage.consumePrecheckedProgram(path, program));
        }
        try (var scope = OresLanguage.openPrecheckedProgram(path, program, checked)) {
            assertThrows(IllegalStateException.class, () ->
                    OresLanguage.consumePrecheckedProgram(path, program + " "));
        }
        try (var scope = OresLanguage.openPrecheckedProgram(path, program, checked)) {
            assertSame(checked, OresLanguage.consumePrecheckedProgram(path, program));
            assertThrows(IllegalStateException.class, () ->
                    OresLanguage.consumePrecheckedProgram(path, program));
        }
        assertNull(OresLanguage.consumePrecheckedProgram(path, program));
    }

    @Test
    void missingPostImplementationMustNotPassLinker() throws Exception {
        String missing = ROUTE.replace(
                "  pub fnc post(String request) : String { return handlers.post(request); }\n", "");
        assertNotEquals(ROUTE, missing, "missing method mutation must change the source");
        Path main = writeSources(CONTRACT, missing, HANDLERS);
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(main));
    }
}
