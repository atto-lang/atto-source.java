package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static dev.oreslang.runtime.ProtocolActorMir.Status.COMMITTED;
import static dev.oreslang.runtime.ProtocolActorMir.Status.ILLEGAL_EDGE;
import static dev.oreslang.runtime.ProtocolActorMir.Status.INVARIANT_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(20)
final class ProtocolGuestReceiptTest {
    private static final String SOURCE = """
            define protocol FileSession as
                initial Unopened;
                Unopened -> Opened on OpenFile;
                Opened -> Opened on ReadFile;
                Opened -> Closed on CloseFile;
                terminal Closed;
            end
            define actor FileServer implements FileSession as
                OpenFile() -> void { transition Opened; }
                ReadFile() -> void { transition Opened; }
                CloseFile() -> void { transition Closed; }
            end
            pub fnc main() -> int {
                val worker = spawn FileServer();
                worker.send(ReadFile());
                val early = worker.get_receipt();
                worker.send(OpenFile());
                val opened = worker.get_receipt();
                worker.send(ReadFile());
                val read = worker.get_receipt();
                worker.send(CloseFile());
                val closed = worker.get_receipt();
                worker.send(ReadFile());
                val late = worker.get_receipt();
                worker.stop();
                return %s;
            }
            """;

    @Test
    void compiledGuestCommitsOnlyLegalFileSessionTurns() throws Exception {
        try (var context = Context.newBuilder().option("engine.WarnInterpreterOnly", "false").build()) {
            for (String result : new String[] {"early", "opened", "read", "closed", "late"}) {
                int expected = result.equals("early") || result.equals("late") ? 2 : 1;
                var source = Source.newBuilder(OresLanguage.ID, SOURCE.formatted(result), "FileSession-" + result + ".atto").build();
                assertEquals(expected, context.eval(source).asInt(), result);
            }
        }
    }

    @Test
    void mismatchedIncarnationTurnAndEdgeCannotAdvanceTheGuestState() {
        assertEquals(4, new ProtocolActorMir.Receipt(8, 8, 3, COMMITTED, 2, 4)
                .checkedDestination(8, 3, 2, 4));
        for (var rejected : new ProtocolActorMir.Receipt[] {
                new ProtocolActorMir.Receipt(7, 8, 3, COMMITTED, 2, 4),
                new ProtocolActorMir.Receipt(8, 7, 3, COMMITTED, 2, 4),
                new ProtocolActorMir.Receipt(8, 8, 2, COMMITTED, 2, 4),
                new ProtocolActorMir.Receipt(8, 8, 3, COMMITTED, 1, 4),
                new ProtocolActorMir.Receipt(8, 8, 3, COMMITTED, 2, 5),
                new ProtocolActorMir.Receipt(8, 8, 3, INVARIANT_FAILED, 2, 4),
                new ProtocolActorMir.Receipt(8, 8, 3, ILLEGAL_EDGE, 2, 2)
        }) {
            assertThrows(IllegalStateException.class, () -> rejected.checkedDestination(8, 3, 2, 4));
        }
        assertEquals(2, new ProtocolActorMir.Receipt(8, 8, 3, INVARIANT_FAILED, 2, 2)
                .checkedDestination(8, 3, 2, 4));
        assertEquals(2, new ProtocolActorMir.Receipt(8, 8, 3, ILLEGAL_EDGE, 2, 2)
                .checkedDestination(8, 3, 2, null));
        assertThrows(IllegalStateException.class, () -> new ProtocolActorMir.Receipt(8, 8, 3, COMMITTED, 2, 2)
                .checkedDestination(8, 3, 2, null));
    }
}
