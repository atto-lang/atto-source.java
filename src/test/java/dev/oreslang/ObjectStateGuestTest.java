package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Objects in {@code state { }}, with the programs that the other compilers run, and copies of objects. */
class ObjectStateGuestTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/fixtures/object-state-v1");

    @TempDir Path files;

    private static List<String> run(Path program) throws Exception {
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.runWithExitStatus(program, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"values", "own_copy", "caught_error", "first_value"})
    void runs(String name) throws Exception {
        Path program = PROGRAMS.resolve("pass/" + name + ".atto");
        String order = Files.readAllLines(program).stream().filter(line -> line.startsWith("// order: "))
                .map(line -> line.substring("// order: ".length())).findFirst().orElseThrow();
        assertEquals(List.of(order.split(" \\| ")), run(program));
    }

    @ParameterizedTest
    @CsvSource({"leaves_the_loan, E_ACTOR_LOAN_ESCAPE", "saved_reference, E_NON_PERSISTABLE_STATE",
            "shallow_copy, E_COPY_SHALLOW_ALIAS", "written_in_a_read_loan, critical-read cannot assign"})
    void refuses(String name, String reason) {
        var failure = assertThrows(Exception.class, () -> run(PROGRAMS.resolve("reject/" + name + ".atto")));
        assertTrue(failure.toString().contains(reason), failure::toString);
    }

    private Path copies(String body) throws Exception {
        return Files.writeString(files.resolve("program.atto"), """
                define class Inner as
                  pub let int n;
                  constructor(int n) { self.n = n; }
                end
                define class Outer as
                  pub let mut Inner inner;
                  constructor(int n) { self.inner = new Inner(n); }
                end
                define class Rows as
                  pub let Array<int> all;
                  constructor() { self.all = [1]; }
                end
                @NoCopy define class Key as
                  pub let int n;
                  constructor(int n) { self.n = n; }
                end
                fnc own(Inner i): Inner { return copy! i; }
                define actor Keeper as
                  receive(ActorMail<Inner> mail): void {
                    let mut mine = copy! mail.value;
                    mine.n = mine.n + 1;
                    stdio.println(to_string(mail.value.n) + " " + to_string(mine.n));
                  }
                end
                pub fnc main(): int { BODY return 0; }
                """.replace("BODY", body));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "val a = new Inner(1); let mut b = copy! a; b.n = 5; stdio.println(to_string(a.n * 10 + b.n)); # 15",
            "val a = new Inner(1); let mut b = own(a); b.n = 5; stdio.println(to_string(a.n * 10 + b.n)); # 15",
            "val a = new Inner(1); val l = borrow! a; let mut b = copy! l; b.n = 5; stdio.println(to_string(a.n * 10 + b.n)); # 15",
            "val a = [new Inner(1)]; let mut b = copy! a[0]; b.n = 5; stdio.println(to_string(a[0].n * 10 + b.n)); # 15",
            "val a = new Outer(1); let mut b = copy!! a; b.inner.n = 5; stdio.println(to_string(a.inner.n * 10 + b.inner.n)); # 15",
            "val k = spawn Keeper(); k.send(new Inner(4)); # 4 5",
    })
    void aCopyIsItsOwnObject(String body, String printed) throws Exception {
        assertEquals(List.of(printed), run(copies(body)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "val a = new Outer(1); val b = copy! a; # E_COPY_SHALLOW_ALIAS",
            "val a = new Rows(); val b = copy! a; # E_COPY_SHALLOW_ALIAS",
            "val a = new Rows(); val b = copy!! a; # E_COPY_GRAPH_UNPROVEN",
            "val a = new Key(1); val b = copy! a; # E_COPY_FORBIDDEN",
            "val a = new Inner(1); val b = take! a; val c = copy! a; # E_MOVED",
    })
    void someObjectsCannotBeCopied(String body, String reason) throws Exception {
        Path program = copies(body);
        var failure = assertThrows(Exception.class, () -> run(program));
        assertTrue(failure.toString().contains(reason), failure::toString);
    }
}
