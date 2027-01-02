package dev.oreslang.launcher;

import dev.oreslang.compiler.EventSourcedActorSourceV1;
import dev.oreslang.runtime.persistence.EventSourcedProgramV1;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class EventSourcedActorCliTest {
    @TempDir Path folder;

    @Test
    void writesALoadableActorAndNeverReplacesOne() throws Exception {
        Path source = folder.resolve("bank.atto"), output = folder.resolve("out");
        try (var input = getClass().getResourceAsStream("/durable-actor/bank_account.atto")) {
            Files.write(source, input.readAllBytes());
        }
        String[] arguments = {"--event-sourced-actor-v1", source.toString(), "-o", output.toString()};
        assertEquals(0, OresMain.exitStatusForArgs(arguments));
        EventSourcedProgramV1 bank = EventSourcedActorSourceV1.load(output);
        assertEquals(bank.stateType().value("", Map.of("owner", "Ann", "balance", 0L, "closed", false)),
            bank.applyEvent(bank.initialState(), bank.eventType().value("Opened", Map.of("owner", "Ann"))));
        assertNotEquals(0, OresMain.exitStatusForArgs(arguments));
    }
}
