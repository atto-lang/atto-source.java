package dev.oreslang;

import dev.oreslang.config.OresProjectConfig;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ProjectManifestImportTest {
    @TempDir Path temp;

    @Test
    void manifestSourceRootsResolveBareImportsThroughCompileAndRuntimeLinking() throws Exception {
        Path project = temp.resolve("project");
        Path src = project.resolve("src");
        Files.createDirectories(src.resolve("pkg"));
        Path main = src.resolve("main.ores");

        Files.writeString(project.resolve(OresProjectConfig.MANIFEST_NAME), """
                schema_version = "1"

                [project]
                name = "manifest-demo"
                root = "."

                [source]
                roots = ["src"]

                [entrypoints]
                main = "src/main.ores"
                """);
        Files.writeString(src.resolve("pkg/greeting.ores"), """
                pub fnc greeting() : string {
                  return "manifest-path";
                }
                """);
        Files.writeString(main, """
                import fnc greeting from "pkg/greeting";

                pub fnc main() : void {
                  stdio.println(greeting());
                  return;
                }
                """);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        var build = LinkedProgramRunner.run(
                main,
                IsolatePolicy.developer(),
                ExecutionProfile.serverJit(),
                Set.of(),
                Map.of(),
                out,
                new ByteArrayOutputStream());

        assertEquals(2, build.units().size());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("manifest-path"));
    }

    @Test
    void importedWildcardActorCallableCannotBypassActorCompositionBoundary() throws Exception {
        Path app = temp.resolve("actor-import");
        Files.createDirectories(app);
        Path child = app.resolve("child.ores");
        Path main = app.resolve("main.ores");

        Files.writeString(child, """
                pub actor fnc child(int value): int {
                  return value + 1;
                }
                """);

        Files.writeString(main, """
                import * as external from "./child.ores";

                actor fnc parent(int value): int {
                  return external.child(value);
                }

                pub routine main(): void {
                  stdio.stdout.write(parent(1));
                  return;
                }
                """);

        var failure = assertThrows(
                dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                () -> LinkedProgramRunner.validate(main));
        assertTrue(failure.detail().contains("actor callable 'external.child'"),
                failure::getMessage);
        assertTrue(failure.detail().contains("mailbox-oriented actor composition"),
                failure::getMessage);
    }

    @Test
    void wildcardNamespaceCannotExtractRoutineOrActorCallableValues() throws Exception {
        Path app = temp.resolve("wildcard-direct-only");
        Files.createDirectories(app);
        Path child = app.resolve("child.ores");
        Path routineMain = app.resolve("routine-main.ores");
        Path actorMain = app.resolve("actor-main.ores");

        Files.writeString(child, """
                pub routine direct_only(int value): int {
                  return value + 1;
                }

                pub actor fnc actor_only(int value): int {
                  return value + 1;
                }
                """);

        Files.writeString(routineMain, """
                import * as external from "./child.ores";

                pub routine main(): void {
                  val callback = external.direct_only;
                  return;
                }
                """);

        Files.writeString(actorMain, """
                import * as external from "./child.ores";

                pub routine main(): void {
                  val callback = external.actor_only;
                  return;
                }
                """);

        var routineFailure = assertThrows(
                dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                () -> LinkedProgramRunner.validate(routineMain));
        assertTrue(routineFailure.detail().contains("routine 'external.direct_only'"),
                routineFailure::getMessage);
        assertTrue(routineFailure.detail().contains("direct-call-only"),
                routineFailure::getMessage);

        var actorFailure = assertThrows(
                dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                () -> LinkedProgramRunner.validate(actorMain));
        assertTrue(actorFailure.detail().contains("actor callable 'external.actor_only'"),
                actorFailure::getMessage);
        assertTrue(actorFailure.detail().contains("scheduler-dispatched"),
                actorFailure::getMessage);
        assertTrue(actorFailure.detail().contains("cannot be extracted"),
                actorFailure::getMessage);

        // A mixed namespace's ordinary public function is still callable.
        Files.writeString(child, Files.readString(child) +
                "\npub fnc ordinary(): int { return 42; }\n");
        Path positiveMain = app.resolve("positive-main.ores");
        Files.writeString(positiveMain, """
                import * as external from "./child.ores";
                pub routine main(): void {
                  stdio.stdout.write(external.ordinary());
                  return;
                }
                """);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(positiveMain, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), Set.of(), Map.of(), out, new ByteArrayOutputStream());
        assertEquals("42", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void importedTailCallsPreserveCallerReturnContracts() throws Exception {
        Path app = temp.resolve("tail-contract-import");
        Files.createDirectories(app);
        Path child = app.resolve("child.ores");
        Path namedMain = app.resolve("named-main.ores");
        Path wildcardMain = app.resolve("wildcard-main.ores");

        Files.writeString(child, """
                pub fnc wrong(): String {
                  return "not-an-int";
                }
                """);

        Files.writeString(namedMain, """
                import fnc wrong from "./child.ores";

                fnc wrapped(): int {
                  return wrong();
                }

                pub routine main(): void {
                  stdio.stdout.write(wrapped());
                  return;
                }
                """);

        Files.writeString(wildcardMain, """
                import * as external from "./child.ores";

                fnc wrapped(): int {
                  return external.wrong();
                }

                pub routine main(): void {
                  stdio.stdout.write(wrapped());
                  return;
                }
                """);

        for (Path entry : List.of(namedMain, wildcardMain)) {
            // Concrete imported signatures now reject this mismatch before
            // execution. Require the actual return-type diagnostic, not an
            // arbitrary import or ownership failure.
            var failure = assertThrows(
                    dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                    () -> LinkedProgramRunner.validate(entry));
            assertTrue(failure.detail().contains("return value has type STRING but expected INT"),
                    failure::getMessage);
        }

        // The same two import routes must still admit a valid return.
        Files.writeString(child, """
                pub fnc wrong(): int { return 42; }
                """);
        for (Path entry : List.of(namedMain, wildcardMain)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            LinkedProgramRunner.run(entry, IsolatePolicy.developer(),
                    ExecutionProfile.serverJit(), Set.of(), Map.of(), out,
                    new ByteArrayOutputStream());
            assertEquals("42", out.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void importFncRejectsDirectOnlyRoutineAndActorCallableAtLinkValidation() throws Exception {
        Path app = temp.resolve("fnc-import-contract");
        Files.createDirectories(app);
        Path routineUnit = app.resolve("routine.ores");
        Path actorUnit = app.resolve("actor.ores");
        Path routineMain = app.resolve("routine-main.ores");
        Path actorMain = app.resolve("actor-main.ores");

        Files.writeString(routineUnit, """
                pub routine work(int value): int {
                  return value + 1;
                }
                """);
        Files.writeString(actorUnit, """
                pub actor fnc work(int value): int {
                  return value + 1;
                }
                """);
        Files.writeString(routineMain, """
                import fnc work from "./routine.ores";
                pub routine main(): void { return; }
                """);
        Files.writeString(actorMain, """
                import fnc work from "./actor.ores";
                pub routine main(): void { return; }
                """);

        for (Path entry : List.of(routineMain, actorMain)) {
            IllegalArgumentException failure = assertThrows(
                    IllegalArgumentException.class,
                    () -> LinkedProgramRunner.validate(entry));
            assertTrue(failure.getMessage().contains("does not match an exported declaration"));
        }
    }

    @Test
    void genericFncsCannotBeReifiedThroughCrossFileImports() throws Exception {
        Path app = temp.resolve("generic-fnc-import-contract");
        Files.createDirectories(app);
        Path child = app.resolve("child.ores");
        Path namedMain = app.resolve("named-main.ores");
        Path wildcardMain = app.resolve("wildcard-main.ores");
        Path classMain = app.resolve("class-main.ores");

        Files.writeString(child, """
                pub fnc identity<T>(T value): T {
                  return value;
                }

                define module exported as
                  pub define class GenericTools as
                    pub static fnc identity<T>(T value): T {
                      return value;
                    }
                    pub static fnc marker(): int { return 42; }
                  end
                end
                """);

        Files.writeString(namedMain, """
                import fnc identity from "./child.ores";
                pub routine main(): void { return; }
                """);

        IllegalArgumentException namedFailure = assertThrows(
                IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(namedMain));
        assertTrue(namedFailure.getMessage().contains("does not match an exported declaration"));

        Files.writeString(wildcardMain, """
                import * as external from "./child.ores";

                pub routine main(): void {
                  val callback = external.identity;
                  return;
                }
                """);

        var wildcardFailure = assertThrows(
                dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                () -> LinkedProgramRunner.validate(wildcardMain));
        assertTrue(wildcardFailure.detail().contains("generic callable 'external.identity' must be specialized by a direct call"),
                wildcardFailure::getMessage);
        assertTrue(wildcardFailure.detail().contains("polymorphic function values are not supported yet"),
                wildcardFailure::getMessage);

        Files.writeString(classMain, """
                import * as external from "./child.ores";

                pub routine main(): void {
                  val callback = external.GenericTools.identity;
                  return;
                }
                """);

        // A file-root wildcard is not a flattening import of nested module
        // classes. Keep that boundary distinct from callable reification.
        var missingClass = assertThrows(
                dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                () -> LinkedProgramRunner.validate(classMain));
        assertTrue(missingClass.detail().contains("unknown structural member 'GenericTools'"),
                missingClass::getMessage);

        Path visibleClassMain = app.resolve("visible-class-main.ores");
        Files.writeString(visibleClassMain, """
                import module exported as external from "./child.ores";
                pub routine main(): void {
                  stdio.stdout.write(external.GenericTools.marker());
                  return;
                }
                """);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(visibleClassMain, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), Set.of(), Map.of(), out, new ByteArrayOutputStream());
        assertEquals("42", out.toString(StandardCharsets.UTF_8),
                "resolve the same class before testing generic extraction");

        Files.writeString(classMain, """
                import module exported as external from "./child.ores";
                pub routine main(): void {
                  val callback = external.GenericTools.identity;
                  return;
                }
                """);
        var classFailure = assertThrows(
                dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                () -> LinkedProgramRunner.validate(classMain));
        assertTrue(classFailure.detail().contains("generic static function"),
                classFailure::getMessage);
        assertTrue(classFailure.detail().contains("GenericTools.identity"),
                classFailure::getMessage);
        assertTrue(classFailure.detail().contains("polymorphic function values are not supported yet"),
                classFailure::getMessage);
    }

    @Test
    void oreslangPathResolvesBareImportsWithoutAManifest() throws Exception {
        Path app = temp.resolve("app");
        Path shared = temp.resolve("shared-root");
        Files.createDirectories(app);
        Files.createDirectories(shared.resolve("common"));
        Path main = app.resolve("main.ores");

        Files.writeString(shared.resolve("common/message.ores"), """
                pub fnc message() : string {
                  return "oreslang-path";
                }
                """);
        Files.writeString(main, """
                import fnc message from "common/message";

                pub fnc main() : void {
                  stdio.println(message());
                  return;
                }
                """);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        var build = LinkedProgramRunner.run(
                main,
                IsolatePolicy.developer(),
                ExecutionProfile.serverJit(),
                Set.of(),
                Map.of(OresProjectConfig.ENV_ORESLANG_PATH, shared.toString()),
                out,
                new ByteArrayOutputStream());

        assertEquals(2, build.units().size());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("oreslang-path"));
    }

    @Test
    void actorClassMayExecuteExplicitCrossFileImportedFunction() throws Exception {
        Path app = temp.resolve("actor-explicit-import");
        Files.createDirectories(app);
        Path helper = app.resolve("helper.ores");
        Path main = app.resolve("main.ores");

        Files.writeString(helper, """
                pub fnc imported_marker(): void {
                  stdio.stdout.write("imported");
                  return;
                }
                """);

        Files.writeString(main, """
                import fnc imported_marker from "./helper.ores";

                define actor Worker as
                  receive(ActorMail<String> mail): void {
                    imports::imported_marker();
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send("go");
                  await worker.get_done();
                  return;
                }
                """);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(
                main,
                IsolatePolicy.developer(),
                ExecutionProfile.serverJit(),
                Set.of(),
                Map.of(),
                out,
                new ByteArrayOutputStream());

        assertEquals("imported", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void actorBareImportedCallableRemainsRejectedWithoutExplicitQualifier() throws Exception {
        Path app = temp.resolve("actor-bare-import");
        Files.createDirectories(app);
        Files.writeString(app.resolve("helper.ores"), """
                pub fnc imported_marker(): void { return; }
                """);
        Path main = app.resolve("main.ores");
        Files.writeString(main, """
                import fnc imported_marker from "./helper.ores";

                define actor Worker as
                  receive(ActorMail<String> mail): void {
                    imported_marker();
                    self.end();
                    return;
                  }
                end

                pub routine main(): void { return; }
                """);
        var failure = assertThrows(dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                () -> LinkedProgramRunner.validate(main));
        assertTrue(failure.getMessage().contains("unknown name 'imported_marker'"),
                failure::getMessage);
    }

    @Test
    void equalSpellingAndTagFromDifferentSourceUnitsRemainNominallyDistinct() throws Exception {
        Path app = temp.resolve("enum-unit-identity");
        Files.createDirectories(app);
        Path foreign = app.resolve("foreign.ores");
        Path main = app.resolve("main.ores");

        Files.writeString(foreign, """
                define enum TrainingError as
                    INVALID_INPUT = 1
                end

                pub fnc foreign_error(): TrainingError {
                    return TrainingError.INVALID_INPUT();
                }
                """);

        Files.writeString(main, """
                import fnc foreign_error from "./foreign.ores";

                define enum TrainingError as
                    INVALID_INPUT = 1
                end

                pub routine main(): void {
                    stdio.stdout.write(
                        TrainingError.INVALID_INPUT() == foreign_error());
                    return;
                }
                """);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(
                main,
                IsolatePolicy.developer(),
                ExecutionProfile.serverJit(),
                Set.of(),
                Map.of(),
                out,
                new ByteArrayOutputStream());

        assertEquals("false", out.toString(StandardCharsets.UTF_8),
                "nominal enum identity must include the defining source unit");

        Path smuggle = app.resolve("smuggle.ores");
        Files.writeString(smuggle, """
                import fnc foreign_error from "./foreign.ores";

                define enum TrainingError as
                    INVALID_INPUT = 1
                end

                fnc wrapped(): TrainingError {
                    return foreign_error();
                }

                pub routine main(): void {
                    stdio.stdout.write(wrapped());
                    return;
                }
                """);

        PolyglotException mismatch = assertThrows(
                PolyglotException.class,
                () -> LinkedProgramRunner.run(
                        smuggle,
                        IsolatePolicy.developer(),
                        ExecutionProfile.serverJit(),
                        Set.of(),
                        Map.of(),
                        new ByteArrayOutputStream(),
                        new ByteArrayOutputStream()));
        assertTrue(mismatch.getMessage().contains("returned")
                        && mismatch.getMessage().contains("TrainingError"),
                mismatch.getMessage());
    }

    @Test
    void resolvedSelfImportByFilenameCannotBypassActorLexicalBoundary() throws Exception {
        Path app = temp.resolve("actor-self-import");
        Files.createDirectories(app);
        Path main = app.resolve("main.ores");

        Files.writeString(main, """
                import fnc helper from "./main.ores";

                pub fnc helper(): int {
                  return 7;
                }

                define actor Worker as
                  pub run(): int {
                    return helper();
                  }
                end

                pub routine main(): void { return; }
                """);

        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(main));
        assertTrue(failure.getMessage().contains("cannot import itself"),
                failure.getMessage());
    }


    @Test
    void nativeAttoExtensionResolvesRelativeAndExtensionlessImports() throws Exception {
        Path app = temp.resolve("atto-import-app");
        Files.createDirectories(app);
        Path helper = app.resolve("helper.atto");
        Path main = app.resolve("main.atto");
        Files.writeString(helper, """
                pub fnc atto_marker(): string {
                  return "native-atto-import";
                }
                """);
        Files.writeString(main, """
                import fnc atto_marker from "./helper";

                pub fnc main(): void {
                  stdio.println(atto_marker());
                  return;
                }
                """);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        var build = LinkedProgramRunner.run(
                main,
                IsolatePolicy.developer(),
                ExecutionProfile.serverJit(),
                Set.of(),
                Map.of(),
                out,
                new ByteArrayOutputStream());
        assertEquals(2, build.units().size());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("native-atto-import"));
    }

    @Test
    void explicitAttoSuffixIsNotRewrittenToLegacyOres() throws Exception {
        Path app = temp.resolve("explicit-atto-import");
        Files.createDirectories(app);
        Path helperAtto = app.resolve("helper.atto");
        Path helperOres = app.resolve("helper.ores");
        Path main = app.resolve("main.atto");
        Files.writeString(helperAtto, """
                pub fnc marker(): string { return "atto"; }
                """);
        Files.writeString(helperOres, """
                pub fnc marker(): string { return "ores"; }
                """);
        Files.writeString(main, """
                import fnc marker from "./helper.atto";
                pub fnc main(): void {
                  stdio.println(marker());
                  return;
                }
                """);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(
                main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("atto"));
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("ores"));
    }

    @Test
    void canonicalExtensionlessImportRejectsLegacyOnlyThenExecutesCanonicalGuest() throws Exception {
        Path app = temp.resolve("canonical-extensionless-import");
        Files.createDirectories(app);
        Path main = app.resolve("main.atto");
        Files.writeString(app.resolve("helper.ores"), "pub fnc marker(): string { return \"legacy\"; }");
        Files.writeString(main, """
                import fnc marker from "./helper";
                pub fnc main(): void {
                  stdio.println(marker());
                  return;
                }
                """);
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(main));
        Files.writeString(app.resolve("helper.atto"), "pub fnc marker(): string { return \"canonical\"; }");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        assertEquals("canonical", out.toString(StandardCharsets.UTF_8).strip());
    }

    @Test
    void attoManifestBareImportsLinkAndExecuteAsGuest() throws Exception {
        Path project = temp.resolve("atto-manifest-execution");
        Path src = project.resolve("src");
        Path tests = project.resolve("tests");
        Files.createDirectories(src.resolve("pkg"));
        Files.createDirectories(tests);
        Path entry = tests.resolve("main.atto");
        Files.writeString(project.resolve(OresProjectConfig.ATTO_MANIFEST_NAME), """
                schema_version = "1"
                [project]
                name = "atto-test"
                root = "."
                [source]
                roots = ["src"]
                [entrypoints]
                main = "tests/main.atto"
                """);
        Files.writeString(src.resolve("pkg/value.atto"), """
                pub fnc answer(): int { return 42; }
                """);
        Files.writeString(entry, """
                import fnc answer from "pkg/value";
                pub routine main(): int { return answer(); }
                """);
        assertEquals(2, LinkedProgramRunner.validate(entry, Map.of()).units().size());
        var result = LinkedProgramRunner.runWithExitStatus(
                entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream());
        assertEquals(2, result.build().units().size());
        assertEquals(42, result.exitStatus());
    }

}
