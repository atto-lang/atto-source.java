package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Built-in callables have one spelling, in snake_case; the older camelCase spelling is not a member. */
final class GuestCallableNamesTest {
    @ParameterizedTest
    @CsvSource(delimiter = '~', value = {
            "flat_map ~ flatMap ~ val int r = await one().NAME(|int x| : Future<int> -> one());",
            "on_success ~ onSuccess ~ val int r = await one().NAME(|int x| : void -> { return; });",
            "log_list ~ logList ~ stdio.stdout.NAME([1, 2]);",
            "log_list_async ~ logList_async ~ await stdio.stdout.NAME([1, 2]);",
            "to_float_exact ~ toFloatExact ~ val float r = Integer.NAME(42);",
            "bit_xor ~ bitXor ~ val int r = Integer.NAME(40, 2);"})
    void onlyTheSnakeCaseSpellingIsAccepted(String name, String old, String statement) {
        assertDoesNotThrow(() -> run(statement.replace("NAME", name)));
        assertThrows(PolyglotException.class, () -> run(statement.replace("NAME", old)));
    }

    @ParameterizedTest
    @CsvSource({"end_with_cleanup, true", "endWithCleanup, false"})
    void theActorCleanupCallIsSnakeCase(String name, boolean accepted) {
        String program = """
                define actor Worker as
                  receive(ActorMail<String> mail): void {
                    self.NAME(|| -> { return; });
                    return;
                  }
                end
                pub suspends routine main(): void { val worker = spawn Worker(); return; }
                """.replace("NAME", name);
        if (accepted) assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program));
        else assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(program));
    }

    private static void run(String statement) throws Exception {
        Context context = Context.newBuilder("ores").out(new ByteArrayOutputStream())
                .option("engine.WarnInterpreterOnly", "false").build();
        try {
            context.eval(Source.newBuilder("ores", """
                    fnc one(): Future<int> { return task { return 1; }; }
                    pub suspends fnc main(): void { %s return; }
                    """.formatted(statement), "names.atto").build());
        } finally {
            // A plain close fails while scheduler threads are still leaving the context.
            context.close(true);
        }
    }
}
