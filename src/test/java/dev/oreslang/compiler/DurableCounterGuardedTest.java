package dev.oreslang.compiler;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DurableCounterGuardedTest {
    private static final String BLOCK = """
        define durable actor Counter as
          state {
            let int count: 0;
          }
          receive(ActorMail<int> mail): void using state.write {
            self.handle_state(critical-write |s| -> { set s.count += mail.value; });
          }
        end
        """;
    private static final String BROKER = """
        define durable actor Counter as
            state count: int = 0;
            receive(ActorMail<int> mail) -> void {
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
            }
        end
        """;

    @Test void producesTheSameDescriptorAndTransition() {
        String direct = DurableCounterSourceV1.emitJava(BROKER);
        assertEquals(direct, DurableCounterSourceV1.emitJava(BLOCK));
        assertEquals(direct, DurableCounterSourceV1.emitJava(BLOCK.replace("+=", "<- s.count +")));
        assertEquals(direct, DurableCounterSourceV1.emitJava(BLOCK.replace("self.handle_state", "handle_state")));
    }

    @Test void deniesBeforeEmission() {
        for (String bad : List.of(
                BLOCK.replace("durable", "persistent"),
                BLOCK.replace("count: 0", "count: 1"),
                BLOCK.replace("using state.write", ""),
                BLOCK.replace("critical-write", "critical-read"),
                BLOCK.replace("s.count", "self.count"),
                BLOCK.replace("set ", ""),
                BLOCK.replace("+=", "= s.count +"),
                BLOCK.replace("+=", "+ ="),
                BLOCK.replace("+=", "< - s.count +"),
                BLOCK.replace("mail.value", "await mail.value"),
                BLOCK.replace("mail.value;", "mail.value; return s;"),
                BLOCK.replace("end", "save_state(): void {} end"))) {
            assertThrows(IllegalArgumentException.class, () -> DurableCounterSourceV1.emitJava(bad), bad);
        }
    }
}
