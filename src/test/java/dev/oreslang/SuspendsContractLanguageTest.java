package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class SuspendsContractLanguageTest {
    private static void accepts(String code) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(code));
    }
    private static void rejects(String code) {
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(code));
    }

    @Test void asyncInvokesSuspendsAndSuspendsAwaitsAsync() throws Exception {
        String source = """
                fnc origin(): Future<int> { return task { return 40; }; }
                suspends fnc bridge(): int { return (await origin()) + 2; }
                fnc outer(): Future<int> { return task { return bridge(); }; }
                pub susp fnc main(): void {
                    stdio.stdout.write(await outer());
                    return;
                }
                """;
        accepts(source);
        java.io.ByteArrayOutputStream stdout = new java.io.ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(stdout).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "suspends.ores")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        assertTrue(stdout.toString().contains("42"), stdout::toString);
    }

    @Test void rejectIllegalCallChains() {
        rejects("""
                suspends fnc inner(): int { return 7; }
                fnc invalid(): int { return inner(); }
                """);
        rejects("""
                suspends fnc inner(): int { return 7; }
                fnc middle(): int { return inner(); }
                fnc outer(): Future<int> { return task { return middle(); }; }
                """);
    }

    @Test void rejectRedundantAndInvalidBlockingContracts() {
        rejects("async suspends fnc invalid(): int { return 1; }");
        rejects("suspends async fnc invalid(): int { return 1; }");
        rejects("fnc read_blocking(): int { return 1; }");
        accepts("async fnc read_blocking(): int { return 1; }");
        accepts("suspends fnc read_blocking(): int { return 1; }");
    }

    @Test void staticMethodCallsRespectEffects() {
        accepts("""
                define class Example as
                  pub static suspends fnc get_blocking(): int { return 7; }
                  pub static fnc obtain(): Future<int> { return task { return Example.get_blocking(); }; }
                end
                """);
        rejects("""
                define class Example as
                  pub static suspends fnc get_blocking(): int { return 7; }
                  pub static fnc invalid(): int { return Example.get_blocking(); }
                end
                """);
    }

    @Test void borrowedReferenceCannotOutliveSuspendsCall() {
        rejects("""
                define class Box as
                  pub let int value = 1;
                end
                suspends fnc operation(): int { return 42; }
                suspends fnc invalid(): int {
                  let Box box = new Box();
                  val &Box view = rt borrow box;
                  val int result = operation();
                  stdio.stdout.write(view.value);
                  return result;
                }
                """);
    }

    @Test
    void nativeOreslangSuspendsAwaitValueExecutesThroughGraalFrontend() throws Exception {
        // Genuine Oreslang parser/typechecker and Polyglot guest execution,
        // not a host-only OresScheduler mock. Because the producer returns
        // immediately this does NOT prove pending actor-await lowering.
        String source = """
                suspends fnc fetch(): int {
                    return 41;
                }
                suspends fnc compute(): int {
                    let int value = await fetch();
                    return value + 1;
                }
                pub suspends fnc main(): void {
                    stdio.stdout.write(compute());
                    return;
                }
                """;
        accepts(source);
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "continuation-locality-guest.ores")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        assertEquals("42", output.toString().trim(),
                "compiled guest must return the shared scalar 42");
    }

}
