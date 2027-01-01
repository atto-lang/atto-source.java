package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An owner from before a loop may be moved right before the loop is left, because that happens once. */
final class LoopMoveBeforeBreakTest {
    private static String program(String body) {
        return """
                define class Box as
                  pub let int n;
                end
                fnc take(rebind Box box): int { return box.n; }
                pub fnc main(): void {
                  let Box box = new Box(7);
                  let int i = 0;
                %s
                }
                """.formatted(body);
    }

    @ParameterizedTest @ValueSource(strings = {
            "loop { stdio.println(to_string(take(take! box))); break; }",
            "loop { set i <- i + 1; if i == 3 do stdio.println(to_string(take(take! box))); break; fi }",
            "while i < 5 { set i <- i + 1; if i == 3 do stdio.println(to_string(take(take! box))); break; fi }",
            "for (let int k = 0; k < 5; set k <- k + 1) { if k == 3 do stdio.println(to_string(take(take! box))); break; fi }",
            "for (val k of [1, 2, 3]) { if k == 3 do stdio.println(to_string(take(take! box))); break; fi }"})
    void moveBeforeBreak(String loop) throws Exception {
        var out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder("ores", program(loop), "main.atto").build());
        }
        assertEquals("7\n", out.toString(StandardCharsets.UTF_8));
    }

    @ParameterizedTest @ValueSource(strings = {
            // The loop comes round again.
            "loop { set i <- take(take! box); if i == 3 do break; fi }",
            "loop { if i == 3 do break; fi set i <- take(take! box); }",
            "loop { set i <- i + 1; if i == 2 do set i <- take(take! box); continue; fi break; }",
            // It may be gone after the loop.
            "loop { set i <- i + 1; if i == 3 do set i <- take(take! box); break; fi } set i <- box.n;",
            "while i < 5 { set i <- i + 1; if i == 3 do set i <- take(take! box); break; fi } set i <- box.n;",
            "for (let int k = 0; k < 5; set k <- k + 1) { if k == 3 do set i <- take(take! box); break; fi } set i <- box.n;",
            "for (val k of [1, 2, 3]) { if k == 3 do set i <- take(take! box); break; fi } set i <- box.n;",
            // A break of the inner loop stays inside the outer one.
            "loop { loop { set i <- take(take! box); break; } if i == 9 do break; fi }"})
    void otherMovesAreRefused(String loop) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(program(loop)));
        assertTrue(failure.getMessage().contains("E_MOVED"), failure::getMessage);
    }

    @Test
    void caughtRuntimeErrorsHaveAMessage() throws Exception {
        var out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder("ores", """
                    pub fnc main(): void {
                      val items = Array.of(1);
                      try { val a = items.get(4); } catch (e) { stdio.println(e.message); }
                      match trap! items.get(5) over
                        on Ok(value) -> { stdio.println("wrong"); }
                        on Err(failure) -> { stdio.println(failure.message); }
                      end
                    }
                    """, "main.atto").build());
        }
        assertEquals("array/list/tuple index 4 outside length 1\narray/list/tuple index 5 outside length 1\n",
                out.toString(StandardCharsets.UTF_8));
    }
}
