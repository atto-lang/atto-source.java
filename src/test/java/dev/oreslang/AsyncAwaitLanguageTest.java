package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AsyncAwaitLanguageTest {
    @Test
    void asyncMainAndNestedAsyncFunctionComposeThroughAwait() throws Exception {
        String program = """
                define module app
                  fnc answer(): Future<int> { return task {
                    return 42;
                  }; }

                  pub async fnc main(): void {
                    val result = await answer();
                    stdio.println(result);
                    return;
                  }
                end
                """;

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "async-await.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();

        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }

        assertTrue(output.toString(StandardCharsets.UTF_8).contains("42"));
    }

    @Test
    void asyncCompositionRequiresAwaitRatherThanDirectTailTransfer() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("""
                        fnc inner(): Future<int> { return task {
                          return 7;
                        }; }

                        fnc bad_outer(): Future<int> { return task {
                          return inner();
                        }; }
                        """));

        String program = """
                fnc inner(): Future<int> { return task {
                  return 7;
                }; }

                fnc outer(): Future<int> { return task {
                  return await inner();
                }; }

                pub susp routine main(): void {
                  stdio.stdout.write(await outer());
                  return;
                }
                """;

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "async-tail-boundary.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();

        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }

        assertTrue(output.toString(StandardCharsets.UTF_8).contains("7"));
    }

    @Test
    void asyncTaskMovesOwnedArgumentsAndReturnsDetachedResult() throws Exception {
        String program = """
                define module app
                  define class Box as
                    pub let int value = 1;
                  end

                  fnc change(Box mut box): Future<Box> { return task {
                    box.value = 99;
                    return box;
                  }; }

                  pub susp fnc main(): void {
                    let original = new Box();
                    val changed = await change(original);
                    stdio.println(changed.value);
                    return;
                  }
                end
                """;

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "async-owned-boundary.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();

        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }

        String text = output.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("99"));
    }
    @Test
    void awaitAcceptsReadyValues() {
        String program = """
                define module app
                  pub susp fnc main(): void {
                    val int value = await 42;
                    return;
                  }
                end
                """;

        // ready-or-future-v1: an ordinary value is already ready.
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                program.replace("val int value", "val string value")));
    }

    @Test
    void asyncActorCallableFollowsTheSameRulesAsSusp() {
        for (String marker : new String[] {"susp", "async"}) {
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck("""
                    define module app
                      pub %s actor fnc burn(int n): int {
                        return n;
                      }
                    end
                    """.formatted(marker)), marker);
        }
    }

    @Test
    void asyncMoveBoundaryRejectsCallerUseAfterTransfer() {
        String program = """
                define module app
                  define class Box as
                    pub let int value = 1;
                  end

                  fnc change(Box mut box): Future<int> { return task {
                    box.value = 99;
                    return box.value;
                  }; }

                  pub susp fnc main(): void {
                    let original = new Box();
                    val changed = await change(original);
                    stdio.println(original.value);
                    stdio.println(changed);
                    return;
                  }
                end
                """;

        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(program));
    }

}