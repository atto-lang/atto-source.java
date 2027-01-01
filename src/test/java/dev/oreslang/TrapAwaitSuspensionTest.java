package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** {@code trap await f} settles a completed or suspended Future; other suspensions stay refused. */
final class TrapAwaitSuspensionTest {
    private static final String PRODUCERS = """
            define class Animal as
            end
            define class Dog extends Animal as
            end
            define class Cat extends Animal as
            end
            fnc ready(): Future<int> { return task { return 7; }; }
            fnc slow(): Future<int> { return task { rt cooperate; return 8; }; }
            fnc broken(bool wait): Future<int> { return task {
              if wait; then rt cooperate; fi
              val Animal animal = new Cat();
              val Dog dog = animal as Dog;
              return 0;
            }; }
            """;

    @Test
    void asyncCallerContinuesAfterCompletedSuspendedAndFailedFutures() throws Exception {
        String source = PRODUCERS + """
                fnc probe(): Future<int> { return task {
                  val Result<int, Error> first = trap await ready();
                  val Result<int, Error> second = trap await slow();
                  val Result<int, Error> early = trap await broken(false);
                  val Result<int, Error> late = trap await broken(true);
                  stdio.stdout.write(first.unwrap());
                  stdio.stdout.write(second.unwrap());
                  stdio.stdout.write(early.is_err());
                  stdio.stdout.write(late.is_err());
                  return 1;
                }; }
                pub susp fnc main(): void {
                  val int finished = await probe();
                  stdio.stdout.write(finished);
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        var output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "trap-await.ores").build());
        }
        assertEquals("78truetrue1", output.toString(StandardCharsets.UTF_8));
    }

    @Test
    void suspensionBesideOrBelowTheAwaitIsStillRefused() {
        for (String operand : new String[] {
                "(1 + await ready())", "await later(await ready())"
        }) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(PRODUCERS + """
                            fnc later(int value): Future<int> { return task { return value; }; }
                            fnc bad(): Future<int> { return task {
                              val Result<int, Error> caught = trap %s;
                              return 0;
                            }; }
                            """.formatted(operand)), operand);
            assertTrue(refused.getMessage().contains("trap expression cannot contain suspension"),
                    refused::getMessage);
        }
    }
}
