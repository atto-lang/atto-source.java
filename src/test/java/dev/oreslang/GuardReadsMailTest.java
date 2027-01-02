package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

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
import org.junit.jupiter.params.provider.CsvSource;

/** A guard reads {@code mail.value} like a local, also in an actor that declares {@code using state.write}. */
@Timeout(60)
final class GuardReadsMailTest {
    @TempDir Path temp;

    private static String program(String kind, String type, String start, String guard, String sent) {
        return """
                define class Box as
                  pub val int value;
                  constructor(int value) { self.value = value; }
                end
                define %s Keeper as
                  state { let %s kept = %s; }
                  receive(ActorMail<%s> mail): void using state.read, state.write {
                    val box = new Box(5);
                    %s
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.kept)));
                  }
                end
                pub susp fnc main(): int {
                  val keeper = await spawn Keeper(); keeper.send(%s); keeper.send(%s);
                  stop! keeper; await keeper.get_done();
                  return 42;
                }
                """.formatted(kind, type, start, type, guard, sent, sent);
    }

    private List<String> run(String source) throws Exception {
        Path file = Files.writeString(temp.resolve("main.atto"), source);
        var out = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        assertEquals(42, result.exitStatus());
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    @ParameterizedTest
    @CsvSource({"define actor", "define serial actor", "define isolated actor"})
    void everyKindOfActorReadsAnInt(String head) throws Exception {
        String guard = "self.handle_state(critical-write |s| -> { set s.kept <- s.kept + mail.value; });";
        assertEquals(List.of("7", "14"), run(program(head.substring("define ".length()), "int", "0", guard, "7")));
    }

    @Test
    void textAndTruthValuesWorkInBlocksConditionsAndResults() throws Exception {
        assertEquals(List.of("ab", "abab"), run(program("actor", "String", "\"\"",
                "self.handle_state(critical-write |s| -> { set s.kept <- s.kept + mail.value; });", "\"ab\"")));
        assertEquals(List.of("true", "true"), run(program("actor", "bool", "false",
                "self.handle_state(critical-write |s| -> { if mail.value do set s.kept <- mail.value; fi });", "true")));
        assertEquals(List.of("9", "0", "9", "0"), run(program("actor", "int", "0",
                "stdio.println(to_string(self.handle_state(critical-read |s| -> s.kept + mail.value)));", "9")));
    }

    @Test
    void onlyTheValueOfAReceivedMailIsRead() {
        String write = "self.handle_state(critical-write |s| -> { set s.kept <- s.kept + %s; });";
        for (String other : new String[] {"box.value", "mail.sequence", "missing.value", "s.value", "self.value"}) {
            Throwable failure = assertThrows(Throwable.class,
                    () -> run(program("actor", "int", "0", write.formatted(other), "7")), other);
            assertFalse(failure instanceof AssertionError, () -> other + ": " + failure);
        }
        // A local of the guard with the name of the mail is that local.
        assertThrows(Throwable.class, () -> run(program("actor", "int", "0",
                "self.handle_state(critical-write |s| -> { val mail = 1; set s.kept <- mail.value; });", "7")));
        Throwable wrong = assertThrows(Throwable.class, () -> run(program("actor", "int", "0", write.formatted("mail.value"), "7")
                .replace("ActorMail<int> mail", "ActorMail<String> mail").replace("send(7)", "send(\"7\")")));
        assertTrue(wrong.toString().contains("type mismatch"), wrong::toString);
    }
}
