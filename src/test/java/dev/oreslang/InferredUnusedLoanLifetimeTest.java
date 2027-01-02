package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** Bounded initial unused-loan inference, not general NLL or field splitting. */
final class InferredUnusedLoanLifetimeTest {
    private static final String CLASS = """
            define class Parcel as
              pub let int number = 42;
            end
            """;
    private static String program(String body) {
        return CLASS + "pub fnc main(): int { " + body + " }";
    }
    private static void executes42(String body) throws Exception {
        String source = program(body);
        OresCompiler.parseAndTypeCheck(source);
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "inferred-unused-loan.atto").build()).asLong());
        }
    }
    private static void rejects(String body) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(program(body)));
        assertTrue(error.getMessage().contains("E_BORROW"), error::getMessage);
    }

    @Test void unusedSharedLoanReleasesOwnerBeforeTake() throws Exception {
        executes42("val original = new Parcel(); val loan = borrow! original; "
                + "val owned = take! original; return owned.number;");
    }
    @Test void unusedExclusiveLoanReleasesOwnerBeforeRead() throws Exception {
        executes42("let mut original = new Parcel(); val loan = borrow! mut original; "
                + "return original.number;");
    }
    @Test void laterSharedUseRetainsLoanAcrossTake() {
        rejects("val original = new Parcel(); val loan = borrow! original; "
                + "val owned = take! original; return owned.number + loan.number;");
    }
    @Test void laterExclusiveUseRetainsLoanAcrossRead() {
        rejects("let mut original = new Parcel(); val loan = borrow! mut original; "
                + "return original.number + loan.number;");
    }
    private static final String AWAIT_PREFIX = """
            define class Parcel as
              pub val int value;
            end
            pub susp fnc main() -> int {
              val p = new Parcel(21);
              val pending = task<int> { return 21; };
              const view = borrow! p;
            """;

    @Test void detachedLastScalarReadAllowsAwaitOfIndependentNamedTask(@TempDir Path directory)
            throws Exception {
        String source = AWAIT_PREFIX + """
                  val m = view.value;
                  val n = await pending;
                  return n + m;
                }
                """;
        Path file = directory.resolve("main.atto");
        Files.writeString(file, source);
        LinkedProgramRunner.validate(file, Map.of());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, err).exitStatus(), err.toString());
    }

    @Test void earlierScalarReadCannotRetireLoanUsedAfterAwait() {
        for (String suffix : new String[]{
                "val n = await pending; return n + view.value; }",
                "val m = view.value; val n = await pending; return n + m + view.value; }",
                "val m = view.value; val n = await pending; if true then return view.value + n; fi return m; }"
        }) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(AWAIT_PREFIX + suffix), suffix);
            assertTrue(error.getMessage().contains("E_LOAN_SUSPEND"), error::getMessage);
        }
    }

    @Test void branchUseIsNeverAssumedDead() {
        rejects("val original = new Parcel(); val loan = borrow! original; "
                + "val owned = take! original; if true then return loan.number; fi return owned.number;");
    }
}
