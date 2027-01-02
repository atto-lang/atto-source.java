package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.stdlib.CoreLibrarySources;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A task composes with the same typed operations as the Future of its result. */
@Timeout(60)
final class TaskCompositionGuestTest {
    @TempDir Path directory;

    private void returns42(String imports, String body) throws Exception {
        Path file = directory.resolve("main.atto");
        Files.writeString(file, imports + "\npub susp fnc main(): int {\n" + body + "\n}\n");
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), err).exitStatus(), err.toString());
    }

    private static String refusal(String body) {
        return assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("pub susp fnc main(): int { " + body + " }"), body).getMessage();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "val e = t.map(|int n| : int -> n + 1); return await e;",
        "return await t.map(|int n| : int -> n + 1);",
        "val Future<int> e = t.map(|int n| : int -> n + 1); return await e;",
        "val e = t.get_ready().map(|int n| : int -> n + 1); return await e;",
        "val r = t.get_ready(); return await r.map(|int n| : int -> n + 1);",
        "return await t.map(|int n| : int -> n + 2).map(|int n| : int -> n - 1);",
        "return await t.flat_map(|int n| : Future<int> -> task<int> { return n + 1; });",
        "val e = t.on_success(|int n| : void -> { stdio.println(n); }); return 1 + await e;",
        "val e = t.map(|int n| : int -> n + 1); val n = await e; t.cancel_task(); return n;",
        "if false then return await t; fi return await t.map(|int n| : int -> n + 1);"
    })
    void aTaskIsMappedLikeItsFuture(String body) throws Exception {
        returns42("", "val t = task<int> { return 41; }; " + body);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '@', value = {
        "val Future<string> e = t.map(|int n| : int -> n + 1); return 1; @ e has type",
        "val Future<string> e = t.flat_map(|int n| : Future<int> -> task<int> { return n; }); return 1; @ e has type",
        "val e = t.map(|string s| : int -> 7); return await e; @ callback input",
        "val e = t.flat_map(|int n| : int -> n); return await e; @ must return Future<T>",
        "t.bogus(); return await t; @ unknown TaskFuture member 'bogus'",
        "val r = t.get_ready(); r.bogus(); return await r; @ unknown Future member 'bogus'"
    })
    void wrongTypesAreRefusedBeforeTheProgramRuns(String body, String says) {
        String message = refusal("val t = task<int> { return 41; }; " + body);
        assertTrue(message.contains(says), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "val e = t.map(|int n| : int -> n); return await t + await e;",
        "val e = t.map(|int n| : int -> n); val f = t.map(|int n| : int -> n); return await e;",
        "val n = await t; val e = t.map(|int n| : int -> n); return await e;",
        "val r = t.get_ready(); val e = r.map(|int n| : int -> n); return await r + await e;"
    })
    void theOneResultIsTakenOnce(String body) {
        String message = refusal("val t = task<int> { return 41; }; " + body);
        assertTrue(message.contains("E_TASK_RESULT_CONSUMED"), message);
    }

    @Test void aSelectSaysHowToWaitForATask() {
        String message = refusal("val t = task<int> { return 41; }; "
                + "return await select<int> { when await t: int n -> n };");
        assertTrue(message.contains("when await t.get_ready()"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "import task from std.task;",
        "import task from \"std.task\";",
        "import task from \"std/task.atto\";",
        "import namespace task from std.task;",
        "import ns task from std.task;",
        "import std.task;",
        "import * as task from std.task;"
    })
    void stdTaskIsImportedByItsOwnName(String imported) throws Exception {
        returns42(imported, """
                val t = task<int> { return 41; };
                val TaskFuture<int> u = task { return 1; };
                task scope { do task { rt cooperate; }; }
                if task.can_admit(0, 1) then return await t + await u; fi
                return 0;
                """);
    }

    @ParameterizedTest
    @ValueSource(strings = {"std.task", "std.thread", "std.perf", "std.string_builder", "std.time", "std.future", "core.num"})
    void aLibraryIsImportedByItsOwnNameWhateverItsModuleIsCalled(String unit) throws Exception {
        returns42("import " + unit.substring(unit.indexOf('.') + 1) + " from " + unit + ";", "return 42;");
    }

    @Test void onlyUnitsWithAnotherModuleNameBindAsANamespace() {
        assertTrue(CoreLibrarySources.namesItsModuleDifferently("atto.std/task"));
        assertFalse(CoreLibrarySources.namesItsModuleDifferently("atto.std/future"));
        assertFalse(CoreLibrarySources.namesItsModuleDifferently("atto.std/no_such_unit"));
    }

    @Test void anActorReadsAStreamButKeepsNoOtherLoanWhileItWaits() {
        String program = """
                define actor Reader as
                  susp receive(ActorMail<int> mail): void {
                    val Array<int> held = [1];
                    %s
                    for await (const n of [1, 2]) { stdio.println(n); }
                    stdio.println(held.length);
                    return;
                  }
                end
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program.formatted("")));
        String message = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                program.formatted("val borrow Array<int> lent = rt borrow held;"))).getMessage();
        assertTrue(message.contains("cannot suspend for async iteration"), message);
    }

    @Test void anAliasRenamesTheLibrary() throws Exception {
        returns42("import task as jobs from std.task;\nimport num from core.num;",
                "if jobs.can_admit(0, 1) then return num.clamp(50, 0, 42); fi return 0;");
    }
}
