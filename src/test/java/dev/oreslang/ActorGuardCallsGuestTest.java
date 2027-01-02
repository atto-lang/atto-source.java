package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** A guard may call what finishes at once and cannot reach the actor, and may create objects. */
class ActorGuardCallsGuestTest {
    private static final String TYPES = """
            define enum Mood { Calm, Busy { level: int } }
            define class Row as
              pub let int amount;
              pub let Mood mood;
              constructor(int amount) { self.amount = amount; self.mood = Mood.Calm; }
              pub twice(): int { return self.amount * 2; }
              pub grow(): void { self.amount = self.amount + 1; }
            end
            fnc doubled(int n): int { return n * 2; }
            fnc risky(int n): int { if n > 0 do throw new Error("bad"); fi return n; }
            fnc raise_it(mut Row r): void { r.amount = r.amount + 10; }
            fnc amount_of(Row r): int { return r.amount; }
            fnc loud(int n): int { stdio.println("x"); return n; }
            fnc run(fnc(int) -> int f): int { return f(1); }
            define actor Other as
              receive(ActorMail<int> mail): void { stdio.println("other"); }
            end
            fnc starts(): int { val o = spawn Other(); return 1; }
            fnc starts_deep(): int { return starts(); }
            fnc tells(ActorRef<Other> o): int { o.send(1); return 1; }
            fnc tells_deep(ActorRef<Other> o): int { return tells(o); }
            """;

    private static String program(String body) {
        return TYPES + """
                define actor Keeper as
                  state {
                    let Array<Row> rows = [];
                    let int n = 1;
                    let Map<string, int> totals = Map.of<string, int>();
                    let Array<Array<int>> grid = [[1]];
                  }
                  own(): int { return 3; }
                  show(int value): void { stdio.println(to_string(value)); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int k = mail.value;
                    self.handle_state(critical-write |s| -> { s.rows.push(new Row(k)); });
                    BODY
                  }
                end
                pub fnc main(): int { val k = spawn Keeper(); k.send(4); return 0; }
                """.replace("BODY", body.replace("WRITE", "self.handle_state(critical-write |s| ->")
                        .replace("READ", "self.handle_state(critical-read |s| ->"));
    }

    @TempDir Path files;

    private String run(String source) throws Exception {
        Path program = Files.writeString(files.resolve("program.atto"), source);
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.runWithExitStatus(program, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                out, new ByteArrayOutputStream());
        return String.join(" ", out.toString(StandardCharsets.UTF_8).lines().toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "WRITE { s.rows[0].grow(); s.n = doubled(s.n) + k; }); self.show(READ s.rows[0].twice() + s.n)); # 16",
            "WRITE { raise_it(borrow! mut s.rows[0]); }); self.show(READ amount_of(s.rows[0]) + doubled(s.n))); # 16",
            "WRITE { val r = borrow! mut s.rows[0]; r.grow(); raise_it(r); }); self.show(READ s.rows[0].amount)); # 15",
            "WRITE { for val r of s.rows do r.grow(); done }); self.show(READ s.rows[0].amount)); # 5",
            "WRITE { s.n = Integer.div_trunc(s.rows[0].amount * 7, doubled(2)); }); self.show(READ s.n)); # 7",
            "self.show(READ { val r = borrow! s.rows[0]; return r.twice() + amount_of(r); })); # 12",
            "self.show(READ { let int sum = 0; for val r of s.rows do set sum <- sum + r.twice(); done return sum; })); # 8",
            "WRITE { s.totals.set(\"a\", doubled(5)); s.n = s.totals.get_optional(\"a\").unwrap_or(0) + s.totals.size; }); self.show(READ s.n)); # 11",
            "WRITE { s.rows[0].mood = Mood.Busy { level: 3 }; }); self.show(READ s.rows[0].mood eq Mood.Calm ? 1 : 2)); # 2",
            "try { WRITE { s.n = 9; s.n = risky(s.n); }); } catch (e) { stdio.println(\"caught\"); } self.show(READ s.n)); # caught 9",
    })
    void runs(String body, String printed) throws Exception {
        assertEquals(printed, run(program(body)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            // Everything that is called, also by a called function, finishes at once and leaves the actor alone.
            "WRITE { s.n = starts(); }); # unproved runtime effect spawn",
            "WRITE { s.n = starts_deep(); }); # unproved runtime effect spawn",
            "val o = spawn Other(); WRITE { o.send(1); }); # .send",
            "val o = spawn Other(); WRITE { s.n = tells_deep(o); }); # .send",
            "WRITE { s.n = loud(1); }); # println",
            "WRITE { s.n = own(); }); # method Keeper.own of an actor",
            "WRITE { s.n = self.own(); }); # not 'self'",
            "val f = |int x|: int -> x + 1; WRITE { s.n = run(f); }); # callable value f",
            "WRITE { s.n = await slow(); }); # AwaitExpr is not allowed",
            // A critical-read guard changes nothing.
            "val x = READ { s.rows[0].grow(); return 1; }); # critical-read cannot change the state",
            "val x = READ { val r = borrow! s.rows[0]; r.grow(); return 1; }); # critical-read cannot change the state",
            "val x = READ { for val r of s.rows do r.grow(); done return 1; }); # E_MUTABILITY",
            "val x = READ { raise_it(borrow! mut s.rows[0]); return 1; }); # critical-read cannot lend",
            "val x = READ { s.rows.push(new Row(1)); return 1; }); # critical-read cannot change",
            "val x = READ { s.grid[0].push(3); return 1; }); # critical-read cannot change the state",
            // The state stays in the guard.
            "val r = READ borrow! s.rows[0]); # ACTOR_STATE_GUARD",
            "val r = READ { val r = borrow! s.rows[0]; return r; }); # Atto ownership error",
            "val Array<Row> out = []; WRITE { out.push(s.rows[0]); }); # E_ACTOR_LOAN_ESCAPE",
            "WRITE { s.n = amount_of(take! s.rows[0]); }); # ACTOR_STATE_GUARD",
    })
    void refuses(String body, String reason) {
        String source = program(body);
        var alone = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(alone.getMessage().contains(reason), alone::getMessage);
        var linked = assertThrows(Exception.class, () -> run(source));
        assertTrue(linked.toString().contains(reason), linked::toString);
    }

    @Test void followsCallsIntoOtherFiles() throws Exception {
        Files.writeString(files.resolve("lib.atto"), """
                pub fnc fine(int n): int { return inner(n) + 1; }
                fnc inner(int n): int { return n * 2; }
                define actor Side as
                  receive(ActorMail<int> mail): void { stdio.println("side"); }
                end
                pub fnc starts(int n): int { return begin(n); }
                fnc begin(int n): int { val s = spawn Side(); return n; }
                """);
        String source = """
                import fnc NAME from "./lib.atto";
                define serial actor Keeper as
                  state { let int n = 4; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    self.handle_state(critical-write |s| -> { s.n = NAME(s.n); });
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.n)));
                  }
                end
                pub fnc main(): int { val k = spawn Keeper(); k.send(4); return 0; }
                """;
        assertEquals("9", run(source.replace("NAME", "fine")));
        var refused = assertThrows(Exception.class, () -> run(source.replace("NAME", "starts")));
        assertTrue(refused.toString().contains("unproved runtime effect spawn"), refused::toString);
    }
}
