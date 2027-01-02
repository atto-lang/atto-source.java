package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Source-level trap/Result/Option regression: the .atto resource is compiled
 * and evaluated as a real guest, not simulated by a Java host implementation.
 */
final class TrapResultOptionHardeningTest {
    private static String fixture(String name) throws Exception {
        try (InputStream input = TrapResultOptionHardeningTest.class.getResourceAsStream(
                "/trap-result-option/" + name)) {
            assertNotNull(input, name + " fixture is missing");
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void ordinaryErrPassesThroughAndNoneRemainsSuccessfulData() throws Exception {
        String source = fixture("ordinary-data.atto");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        Source guest = Source.newBuilder(
                OresLanguage.ID, source, "ordinary-data.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(stdout).build()) {
            context.eval(guest);
        }
        assertEquals("true:true:true:true:true:true:true",
                stdout.toString(StandardCharsets.UTF_8));
    }

    private static String run(String source) throws Exception {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        Source guest = Source.newBuilder(OresLanguage.ID, source, "trap.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(stdout).build()) {
            context.eval(guest);
        }
        return stdout.toString(StandardCharsets.UTF_8);
    }

    /** atto-source.cranelift and atto-source.llvm run the same program and expect the same lines. */
    @Test
    void trapTakesOneOptionLayerApartAndTrapBangQuestionKeepsIt() throws Exception {
        String source = fixture("trap-forms.atto");
        String expected = String.join("\n", source.lines().filter(line -> line.startsWith("// out: "))
                .map(line -> line.substring("// out: ".length())).toList()) + "\n";
        assertEquals(21, expected.lines().count());
        assertEquals(expected, run(source));
    }

    /** A generic function gives the Result its signature says, also when T is an Option. */
    @Test
    void trapInAGenericFunctionKeepsTheOptionThatTStandsFor() throws Exception {
        assertEquals("true:true:5:true", run("""
                fnc wrap<T>(T value): Result<T, Error> { return trap! value; }
                fnc plain<T>(Option<T> value): Result<T, Error> { return trap! value; }
                pub fnc main(): void {
                  val Option<int> none = None;
                  val Result<Option<int>, Error> kept = wrap(none);
                  stdio.stdout.write(kept.is_ok());
                  stdio.stdout.write(":");
                  stdio.stdout.write(kept.unwrap().is_none());
                  stdio.stdout.write(":");
                  val Option<int> some = Some(5);
                  stdio.stdout.write(plain(some).unwrap());
                  stdio.stdout.write(":");
                  val Option<int> missing = None;
                  stdio.stdout.write(plain(missing).is_err());
                  return;
                }
                """));
    }

    @Test
    void theOptionIsGoneFromTheTypeOfATrap() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("""
                        fnc missing(): Option<int> { return None; }
                        pub fnc main(): void {
                          val Result<Option<int>, Error> kept = trap! missing();
                          return;
                        }
                        """));
        assertTrue(error.getMessage().contains("has type Named[name=Result, arguments=[INT"), error::getMessage);
    }

    @Test
    void trapBangQuestionNeedsSpaceAndACall() {
        for (String line : new String[] {
                "fnc f(): Option<int> { return None; } fnc g(): void { val r = trap!?f(); return; }",
                "fnc f(): Option<int> { return None; } fnc g(): void { val r = trap! ? f(); return; }",
                "trap!? fnc f(): Option<int> { return None; }"}) {
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(line), line);
        }
    }

    @Test
    void nestedAwaitCannotBeHiddenInsideTrapExpression() throws Exception {
        String source = fixture("nested-await-reject.atto");
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(error.getMessage().contains("trap expression cannot contain suspension"),
                error::getMessage);
    }

    @Test
    void pendingFutureCannotBeRepresentedAsTrappedCompletion() throws Exception {
        String source = fixture("pending-future-reject.atto");
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(error.getMessage().contains("trap expression cannot wrap Future"),
                error::getMessage);
    }

    @Test
    void trapResultDoesNotDiscardTheWidenedErrorType() throws Exception {
        String source = fixture("implicit-flatten-reject.atto");
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
    }
}
