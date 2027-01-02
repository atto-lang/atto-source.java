package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** A {@code handle_state} body may loop, may name an element of a state field, and may end with a value. */
@Timeout(120)
final class ActorGuardLoopsGuestTest {
    @TempDir Path temp;

    /** Three messages, 1 to 3, for an actor with the {@code state} and the {@code turn} given. */
    private static String program(String state, String turn) {
        return """
                define actor Worker as
                  state { %s }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int m = mail.value;
                    %s
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; i++) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """.formatted(state, turn);
    }

    /** Ordinary and serial actors give the same output. */
    private void check(String state, String turn, List<String> output, List<String> reports) throws Exception {
        String ordinary = program(state, turn);
        for (String program : List.of(ordinary, ordinary.replace("define actor", "define serial actor"))) output(program, output, reports);
    }

    private void output(String program, List<String> output, List<String> reports) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
        assertEquals(output, out.toString(StandardCharsets.UTF_8).lines().toList(), err::toString);
        assertEquals(reports, err.toString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("actor ")).toList());
        assertEquals(0, status);
    }

    private static final String NUMBERS = "let Array<int> a = new Array<int>(); let int n = 0;";

    @Test void anElementIsReadAndWritten() throws Exception {
        check(NUMBERS, """
                self.handle_state(critical-write |s| -> { s.a.add(m); s.a[0] = s.a[0] + 10; s.n = s.a[m - 1]; });
                stdio.println(to_string(self.handle_state(critical-read |s| -> s.a[0])) + " "
                    + to_string(self.handle_state(critical-read |s| -> s.n)));
                """, List.of("11 11", "21 2", "31 3"), List.of());
    }

    @Test void anElementOfAnInnerArray() throws Exception {
        check("let Array<Array<int>> rows = Array.of(Array.of(1, 2), Array.of(3, 4));", """
                self.handle_state(critical-write |s| -> { s.rows[1][0] = s.rows[1][0] + m; });
                stdio.println(self.handle_state(critical-read |s| -> s.rows[0][0] + s.rows[1][0]));
                """, List.of("5", "7", "10"), List.of());
    }

    @Test void everyKindOfLoop() throws Exception {
        check(NUMBERS, """
                self.handle_state(critical-write |s| -> {
                  s.a.add(m);
                  s.n = 0;
                  for (let int i = 0; i < s.a.size; i++) { if s.a[i] == 2 do continue; fi s.n = s.n + s.a[i]; }
                  for val x of s.a do s.n = s.n + x * 10; if x == 2 do break; fi done
                  let int k = 0;
                  while k < 2 do set k <- k + 1; s.n = s.n + 100; done
                  loop { s.n = s.n + 1000; if s.n > 3000 do break; fi }
                });
                stdio.println(self.handle_state(critical-read |s| -> s.n));
                """, List.of("3211", "3231", "3234"), List.of());
    }

    @Test void aFailureInALoopIsUndone() throws Exception {
        check(NUMBERS, """
                self.handle_state(critical-write |s| -> {
                  s.a.add(m);
                  for (let int i = 0; i < m; i++) { if m == 2 do s.a[i + 1] = 7; fi s.a[i] = s.a[i] + 1; }
                });
                stdio.println(to_string(self.handle_state(critical-read |s| -> s.a[0])) + " "
                    + to_string(self.handle_state(critical-read |s| -> s.a.size)));
                """.replace("i < m", "i < s.a.size"), List.of("2 1", "3 2"),
                List.of("actor Worker restarted after a failure: array/list/tuple index 2 outside length 2"));
    }

    @Test void aBlockThatEndsWithAValue() throws Exception {
        check(NUMBERS, """
                val int total = self.handle_state(critical-write |s| -> { s.a.add(m); s.n = s.n + m; return s.n; });
                val twice = self.handle_state(critical-read |s| -> {
                  let int t = 0;
                  for val x of s.a do set t <- t + x; done
                  return t * 2;
                });
                stdio.println(to_string(total) + " " + to_string(twice));
                """, List.of("1 2", "3 6", "6 12"), List.of());
    }

    @Test void aBlockWithAValueThatFailsIsUndone() throws Exception {
        check(NUMBERS, """
                val int total = self.handle_state(critical-write |s| -> {
                  s.n = s.n + m;
                  if m == 2 do s.n = s.a[9]; fi
                  return s.n;
                });
                stdio.println(total);
                """, List.of("1", "4"),
                List.of("actor Worker restarted after a failure: array/list/tuple index 9 outside length 0"));
    }

    /** Numbers and text alone live in a smaller store; a guard over them may loop all the same. */
    @Test void stateOfNumbersAlone() throws Exception {
        check("let int n = 0; let bool odd = false; let String text = \"\";", """
                self.handle_state(critical-write |s| -> {
                  let int k = 0;
                  while k < m do set k <- k + 1; s.n = s.n + k; done
                  for (let int i = 0; i < 1000; i++) { s.odd = !s.odd; }
                  s.text = s.text + "x";
                });
                stdio.println(to_string(self.handle_state(critical-read |s| -> s.n)) + self.handle_state(critical-read |s| -> s.text)
                    + to_string(self.handle_state(critical-read |s| -> { let int t = 0; loop { set t <- t + 1; if t > s.n do break; fi } return t; })));
                """, List.of("1x2", "4xx5", "10xxx11"), List.of());
    }

    /** No other message runs before a guard ends, so a loop there may hold a row, also across an inner loop. */
    @Test void rowsAreLentToALoop() throws Exception {
        String source = "pub define inverted class Row as pub let int id; pub let int sum; end\n"
                + program("let InvertedArray<Row> rows = new InvertedArray<Row>(); let int n = 0;", """
                self.handle_state(critical-write |s| -> {
                  s.rows.push(m, 0);
                  for (borrow! mut r of s.rows) { for (let int i = 0; i < 3; i++) { r.sum = r.sum + r.id; } s.n = s.n + 1; }
                });
                const int all = self.handle_state(critical-read |s| -> {
                  let int t = 0;
                  for (const r of s.rows) { let int i = 0; while i < 2 do set i <- i + 1; set t <- t + r.sum; done }
                  return t;
                });
                stdio.println(to_string(all) + " " + to_string(self.handle_state(critical-read |s| -> s.n)));
                """);
        for (String program : List.of(source, source.replace("define actor", "define serial actor"))) {
            output(program, List.of("6 1", "24 3", "60 6"), List.of());
        }
    }

    @Test void rowsAreSortedInAGuard() throws Exception {
        String source = "pub define inverted class Row as pub let int id; pub let String name; end\n"
                + program("let InvertedArray<Row> rows = new InvertedArray<Row>();", """
                self.handle_state(critical-write |s| -> {
                  s.rows.push(5 - m, "r");
                  s.rows.sort_by_key(|r| -> r.id);
                  if m == 2 do s.rows.sort_by_key(|r| -> 0 - r.id); s.rows.remove_at(7); fi
                });
                stdio.println(self.handle_state(critical-read |s| -> { let int t = 0; for (const r of s.rows) { set t <- t * 10 + r.id; } return t; }));
                """);
        for (String program : List.of(source, source.replace("define actor", "define serial actor"))) {
            output(program, List.of("4", "24"),
                    List.of("actor Worker restarted after a failure: array/list/tuple index 7 outside length 2"));
        }
    }

    private static void refused(String turn, String reason) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(program(NUMBERS, turn)), turn);
        assertTrue(failure.getMessage().contains(reason), () -> turn + "\n" + failure.getMessage());
    }

    @Test void whatAGuardStillRefuses() {
        refused("self.handle_state(critical-read |s| -> { s.a[0] = 1; });", "critical-read cannot assign an element");
        refused("self.handle_state(critical-read |s| -> { while s.n < 3 do s.n = s.n + 1; done });", "critical-read cannot assign");
        refused("loop { self.handle_state(critical-write |s| -> { s.n = 1; break; }); }", "BreakStmt is not allowed");
        refused("loop { self.handle_state(critical-write |s| -> { s.n = 1; continue; }); }", "ContinueStmt is not allowed");
        refused("self.handle_state(critical-write |s| -> { while s.n < 3 do self.send(s.n); done });", "a guard cannot call");
        refused("self.handle_state(critical-write |s| -> { loop { return; } });", "ReturnStmt is not allowed");
        refused("self.handle_state(critical-write |s| -> { for val s of s.a do done });", "cannot reuse the guard name");
        refused("let Array<int> b = Array.of(1); self.handle_state(critical-write |s| -> { b[0] = s.n; });",
                "only its state fields and its own locals");
        refused("val b = self.handle_state(critical-read |s| -> s)[0];", "cannot leave its guard");
        refused("val b = self.handle_state(critical-read |s| -> { return s; });", "cannot leave its guard");
        refused("val b = self.handle_state(critical-read |s| -> { val c = s.a; return c; });", "E_ACTOR_LOAN_ESCAPE");
        refused("val b = self.handle_state(critical-write |s| -> { s.n = 1; });", "a block that ends with 'return value;'");
        refused("val b = self.handle_state(critical-write |s| -> { if m > 1 do return 4; fi return s.n; });", "ReturnStmt is not allowed");
    }
}
