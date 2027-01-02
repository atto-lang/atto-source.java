package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorFixedStateInitTest {
    private static String program(String body, String later) {
        return """
                define actor Cells as
                  state { let Array<int> entries = new Array<int>(); val int size; }
                  init(int n): void using state.write {
                    self.handle_state(critical-write |s| -> { %s });
                  }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    %s
                    stdio.println(self.handle_state(critical-read |s| -> s.size));
                  }
                end
                pub fnc main(): int {
                  val a = spawn Cells(42);
                  a.send(1);
                  return 0;
                }
                """.formatted(body, later);
    }

    private static void refuse(String source, String reason) {
        var error = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(error.getMessage().contains(reason), error::getMessage);
        assertFalse(error.getMessage().contains("$state_"), error::getMessage);
    }

    @Test void oneWritePerSuccessfulPath() {
        OresCompiler.parseAndTypeCheck(program("s.size = n;", ""));
        OresCompiler.parseAndTypeCheck(program("if n > 0 do s.size = n; else s.size = 0; fi", ""));
    }

    @Test void onStartMayAlsoInitializeABlankVal() {
        String source = program("set s.size <- 42;", "").replace("init(int n)", "on_start()")
                .replace("spawn Cells(42)", "spawn Cells()");
        OresCompiler.parseAndTypeCheck(source);
        refuse(source.replace("set s.size <- 42;", "s.entries.add(1);"), "did not initialize field");
    }

    @Test void oneMissingPathIsRejected() {
        refuse(program("if n > 0 do s.size = n; fi", ""), "did not initialize field");
    }

    @Test void aReadMustFollowInitialization() {
        refuse(program("s.size = s.size + 1;", ""), "read before constructor initialization");
    }

    @Test void neitherASecondWriteNorALoopMayInitialize() {
        refuse(program("s.size = n; s.size = 0;", ""), "immutable");
        refuse(program("while n > 0 do s.size = n; done", ""), "immutable");
    }

    @Test void declarationsAndLaterTurnsRemainFixed() {
        refuse(program("s.size = n;", "").replace("val int size;", "val int size = 0;"), "immutable");
        refuse(program("s.size = n;", "self.handle_state(critical-write |s| -> { s.size = 0; });"), "immutable");
    }
}
