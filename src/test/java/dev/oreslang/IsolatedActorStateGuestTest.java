package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An isolated actor keeps its state in {@code state { }} and behaves like any other actor with it. */
@Timeout(120)
final class IsolatedActorStateGuestTest {
    @TempDir Path temp;

    /** The output, and the reports of the supervisor after it. */
    private List<String> run(String program) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
        assertEquals(42, result.exitStatus(), err.toString(StandardCharsets.UTF_8));
        return java.util.stream.Stream.concat(out.toString(StandardCharsets.UTF_8).lines(),
                err.toString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("actor "))).toList();
    }

    private static String counter(String using) {
        return """
                define isolated actor Own as
                  state { let int seen = 0; }
                  init(int first): void USING { self.handle_state(critical-write |s| -> { s.seen = first; }); }
                  receive(ActorMail<int> mail): void USING {
                    val n = mail.value;
                    self.handle_state(critical-write |s| -> { s.seen = s.seen + n; });
                    if n == 3 do throw! new Error("three"); fi
                    stdio.println("own " + to_string(self.handle_state(critical-read |s| -> s.seen)));
                  }
                end
                """.replace("USING", using);
    }

    @ParameterizedTest @ValueSource(strings = {"", "using state.read, state.write"})
    void initSetsTheStateOfEachActor(String using) throws Exception {
        assertEquals(List.of("own 41", "own 43", "own 6"), run(counter(using) + """
                pub susp fnc main(): int {
                  val a = spawn Own(40); val b = spawn Own(5);
                  a.send(1); a.send(2);
                  stop! a; await a.get_done();
                  b.send(1);
                  stop! b; await b.get_done();
                  return 42;
                }
                """));
    }

    @Test
    void aFailedMessageIsUndoneAndTheActorRestarts() throws Exception {
        assertEquals(List.of("own 41", "own 46", "actor Own restarted after a failure: three"),
                run(counter("using state.read, state.write") + """
                pub susp fnc main(): int {
                  val a = spawn Own(40);
                  a.send(1); a.send(3); a.send(5);
                  stop! a; await a.get_done();
                  return 42;
                }
                """));
    }

    @ParameterizedTest @ValueSource(strings = {"actor Own|isolated actor Peer",
            "isolated actor Own|isolated actor Peer", "actor Own|actor Peer"})
    void eachActorHasItsOwnArray(String kinds) throws Exception {
        String[] kind = kinds.split("\\|");
        String program = """
                define actor Peer as
                  receive(ActorMail<Array<int>> mail): void {
                    val Array<int> got = copy! mail.value;
                    stdio.println("peer got " + to_string(got[0]));
                    got[0] = 7;
                    self.send(got[0]);
                  }
                end
                define actor Own as
                  state { let int seen = 0; }
                  susp receive(ActorMail<Array<int>> mail): void using state.read, state.write {
                    val Array<int> got = copy! mail.value;
                    val peer = spawn Peer();
                    peer.send(copy! got);
                    got[0] = 2;
                    const int back = (await peer.outputs.next()).value.unwrap().value;
                    self.handle_state(critical-write |s| -> { s.seen = back; });
                    val seen = self.handle_state(critical-read |s| -> s.seen);
                    stdio.println("own has " + to_string(got[0]) + " and saw " + to_string(seen));
                    stop! peer; await peer.get_done();
                    self.send(0);
                  }
                end
                pub susp fnc main(): int {
                  val a = spawn Own();
                  val Array<int> xs = [1, 2];
                  a.send(copy! xs);
                  xs[0] = 3;
                  await a.outputs.next();
                  stop! a; await a.get_done();
                  stdio.println("main has " + to_string(xs[0]));
                  return 42;
                }
                """.replace("define actor Own", "define " + kind[0]).replace("define actor Peer", "define " + kind[1]);
        assertEquals(List.of("peer got 1", "own has 2 and saw 7", "main has 3"), run(program));
    }

    @ParameterizedTest @ValueSource(strings = {"let int seen = 0;", "val int seen = 0;", "let Array<int> seen = [1];"})
    void plainFieldsAreRefused(String field) {
        var refused = assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                define isolated actor Own as
                  FIELD
                  receive(ActorMail<int> mail): void { return; }
                end
                """.replace("FIELD", field)));
        assertTrue(refused.getMessage().contains("E_ACTOR_FIELD: isolated actor 'Own' has the plain field "
                + "'seen'; declare its state in state { }"), refused::getMessage);
    }
}
