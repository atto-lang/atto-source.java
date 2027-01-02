package dev.oreslang;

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

/** Every await commits, also when nothing is left to wait for (atto-spec chapter 18, S-67). */
@Timeout(120)
final class ActorAwaitCommitGuestTest {
    @TempDir Path temp;

    private int run(String program, ByteArrayOutputStream out, ByteArrayOutputStream err) throws Exception {
        return LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
    }

    private void check(String program, int status, List<String> output, List<String> reports) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int actual = run(program, out, err);
        assertEquals(output, out.toString(StandardCharsets.UTF_8).lines().toList(), err::toString);
        assertEquals(reports, err.toString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("actor ")).toList());
        assertEquals(status, actual);
    }

    /** The receive adds 10, waits for something that is there already, adds 100 and fails the first time. */
    private void keepsTheTen(String before, String wait, List<String> output) throws Exception {
        check("""
                define serial actor Steps as
                  state { let int n = 0; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int k = mail.value;
                %s
                    self.handle_state(critical-write |s| -> { s.n = s.n + 10; });
                %s
                    self.handle_state(critical-write |s| -> { s.n = s.n + 100; });
                    if k == 1 do throw! new Error("after the wait"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.n)));
                  }
                end
                pub susp fnc main(): int {
                  val s = spawn Steps();
                  s.send(1);
                  s.send(2);
                  return 0;
                }
                """.formatted(before, wait), 0, output, List.of("actor Steps restarted after a failure: after the wait"));
    }

    @Test void anAwaitOfAFinishedFutureCommits() throws Exception {
        keepsTheTen("val early = process.sleep_async(1); await process.sleep_async(50);", "await early;", List.of("120"));
    }

    @Test void aReadOfAFullChannelCommits() throws Exception {
        keepsTheTen("val Channel<int> ch = Channel.new<int>(4); writech ch, 5;",
                "val int got = readch ch;", List.of("120"));
    }

    @Test void aWriteWithRoomCommits() throws Exception {
        keepsTheTen("val Channel<int> ch = Channel.new<int>(4);",
                "writech ch, 5;", List.of("120"));
    }

    @Test void aSelectValueThatIsReadyCommits() throws Exception {
        keepsTheTen("val Channel<int> ch = Channel.new<int>(4); writech ch, 5;",
                "val int got = await select { case readch ch: val got -> got };", List.of("120"));
    }

    @Test void aSelectStatementThatIsReadyCommits() throws Exception {
        keepsTheTen("val Channel<int> ch = Channel.new<int>(4); writech ch, 5;",
                "do select { case readch ch: val got { stdio.println(\"got\"); } }", List.of("got", "got", "120"));
    }
}
