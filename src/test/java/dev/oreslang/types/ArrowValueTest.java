package dev.oreslang.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.OresLanguage;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code set a <- value} accepts every value that {@code a = value} did, also where only the type shows it. */
class ArrowValueTest {
    private static final String DECLARATIONS = """
            define class Box as
              pub let int value;
              constructor(int v) { self.value = v; }
            end
            fnc look(int n): int { return n; }
            fnc make(int n): Box { return new Box(n); }
            """;

    private static long run(String body) {
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(OresLanguage.ID, DECLARATIONS + "pub fnc main(): int {\n" + body + "\n}\n").asLong();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "let int k = 3; set k <- if k > 2 then k + 39 else k + look(1) fi; return k;",
            "let int k = 3; set k <- k > 2 ? look(42) : k; return k;",
            "let int k = 3; try { throw! new Error(\"abc\"); } catch (e) { let string r = \"\"; set r <- e.message;"
                    + " if r eq \"abc\" then return 42; fi } return k;",
            "let string word = \"\"; let Array<string> words = [\"GET\", \"key\"]; set word <- words[1];"
                    + " if word eq \"key\" && words[1] eq \"key\" then return 42; fi return 0;",
    })
    void plainValuesAreRead(String body) {
        assertEquals(42, run(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "set a <- if n > 2 then new Box(42) else make(6) fi;",
            "set a <- n > 2 ? make(42) : new Box(5);",
            "let Box x = new Box(42); let Box y = new Box(8); set a <- n > 2 ? take! x : take! y;",
            "set a <- match n over on 3 -> new Box(42) on _ -> make(4) end;",
            "set a <- sync task<Box> { return new Box(42); };",
    })
    void branchesThatAllGiveANewObjectMakeTheTargetItsOwner(String update) {
        assertEquals(42, run("let Box a = new Box(1); let int n = 3; " + update + " return a.value;"));
    }

    @Test
    void aBranchThatOnlyNamesAnObjectIsStillRefused() {
        String message = assertThrows(PolyglotException.class, () -> run(
                "let Box a = new Box(1); let Box x = new Box(2); let int n = 3;"
                        + " set a <- n > 2 ? x : new Box(3); return a.value;")).getMessage();
        assertTrue(message.contains("E_COPY_GRAPH_UNPROVEN"), message);
    }

    /** Inside a guard the arrow is read like any other value, for a local and for a state field. */
    @ParameterizedTest
    @ValueSource(strings = {
            "let int x = 0; set x <- s.count; set s.count <- x + 1;",
            "let int x = 41; set s.count <- x; set s.count <- s.count + 1;",
            "val int x = 42; set s.count <- x;",
            "set s.count <- s.spare;",
            "let int x = 0; if s.count > 0 then set x <- s.spare; set s.count <- x; fi",
    })
    void aGuardReadsAPlainPlaceAfterTheArrow(String body) {
        assertEquals("42", actor("critical-write", body));
    }

    @Test
    void aReadOnlyGuardStillCannotSetState() {
        assertTrue(assertThrows(PolyglotException.class, () -> actor("critical-read", "set s.count <- s.spare;"))
                .getMessage().contains("critical-read cannot assign state field 'count'"));
    }

    private static String actor(String guard, String body) {
        var out = new java.io.ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
            context.eval(OresLanguage.ID, """
                    define serial actor Worker as
                      state { let int count = 41; let int spare = 42; }
                      receive(ActorMail<int> mail): void {
                        self.handle_state(GUARD |s| -> { BODY });
                        val n = self.handle_state(critical-read |s| -> s.count);
                        self.send(n);
                        self.end();
                      }
                    end
                    pub async routine main(): void {
                      val worker = spawn Worker();
                      await worker.get_ready();
                      worker.send(1);
                      stdio.stdout.write((await worker.outputs.next()).value.unwrap().value);
                      await worker.get_done();
                    }
                    """.replace("GUARD", guard).replace("BODY", body));
        }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }
}
