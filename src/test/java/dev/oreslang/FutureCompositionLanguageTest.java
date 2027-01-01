package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import dev.oreslang.compiler.OresCompiler;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

final class FutureCompositionLanguageTest {

    @Test
    void mapComposeFlatMapAndOnSuccessStayOnOresFutureSurface() throws Exception {
        String program = """
                fnc base(): Future<int> { return task {
                  return 20;
                }; }

                fnc twice(int value): Future<int> { return task {
                  return value * 2;
                }; }

                pub suspends fnc main(): void {
                  val Future<int> mapped = base().map(|int value| -> {
                    return value + 1;
                  });

                  val Future<int> composed = mapped.compose(|int value| -> {
                    return twice(value);
                  });

                  val Future<int> observed_future = composed.on_success(|int value| -> {
                    stdio.stdout.write("seen:");
                    stdio.stdout.write(value);
                    stdio.stdout.write(":");
                    return;
                  });

                  val int answer = await observed_future;
                  stdio.stdout.write(answer);
                  stdio.stdout.write(":");

                  val Future<int> flat = base().flat_map(|int value| -> {
                    return twice(value);
                  });
                  stdio.stdout.write(await flat);
                  return;
                }
                """;

        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program));
        assertEquals("seen:42:42:40", run(program));
    }

    @Test
    void voidFutureOnSuccessPassesNullThroughOneCallbackSlot() throws Exception {
        String program = """
                fnc no_value(): Future<void> { return task {
                  return;
                }; }

                pub suspends fnc main(): void {
                  val Future<void> observed = no_value().on_success(|void ignored| -> {
                    stdio.stdout.write("seen");
                    return;
                  });
                  await observed;
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program));
        assertEquals("seen", run(program));
    }

    @Test
    void mapKeepsNestedFutureUntilAnExplicitSecondAwait() throws Exception {
        String program = """
                pub fnc initial(): Future<int> { return task { return 20; }; }
                pub fnc double_it(int value): Future<int> { return task { return value * 2; }; }

                pub suspends fnc main(): void {
                    val Future<Future<int>> nested = initial().map(|int value| -> {
                        return double_it(value);
                    });
                    val Future<int> inner = await nested;
                    stdio.stdout.write(await inner);
                    return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program));
        assertEquals("40", run(program),
                "map must preserve nested Future identity and require both awaits");
    }

    private static String run(String program) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "future-compose.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();

        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }

        return output.toString(StandardCharsets.UTF_8);
    }
}
