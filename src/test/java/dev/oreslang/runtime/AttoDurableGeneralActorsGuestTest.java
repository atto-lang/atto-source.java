package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The ledger program that atto-source.net also runs, unchanged. Its checks hold
 * the same schema, state and message bytes, so either backend can read a table
 * that the other one wrote.
 */
final class AttoDurableGeneralActorsGuestTest {
    private static final String SCHEMA = "state:f444e88e2b382206d60b8078b2928e216f76a77caa87b3b33b15721a2796ea7e";
    private static final String STATE = "4154544F415330310000000300036C6F67030000001273746172742C612CC3A4E282ACF09F98802C"
            + "0005636F756E7401000000000000000200036F64640200";
    private static final String MESSAGE = "53C3A4E282ACF09F9880";

    @TempDir Path folder;

    @Test
    void textNumbersAndFlagsAreStoredAsOnDotnet() throws Exception {
        String source = Files.readString(Path.of("src/test/resources/durable-general-actors/ledger.atto"));
        List<Context> contexts = new ArrayList<>();
        ExecutorService storage = Executors.newFixedThreadPool(2);
        var outputs = new ConcurrentLinkedQueue<String>();
        HexFormat hex = HexFormat.of().withUpperCase();
        try (var sqlite = SqliteDurableActorStore.open(folder.resolve("actors.db"))) {
            var nodes = List.of(AttoDurableKeyedActorsGuestTest.link(contexts, "a", source));
            try (var table = new AttoDurableKeyedActorsV1(sqlite, storage, "tenant", "test", "Ledger",
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), 4, nodes,
                    (key, id, value) -> outputs.add(id + "=" + value), null)) {
                table.tell("k", "m1", "a").get(60, TimeUnit.SECONDS);
                table.tell("k", "m2", "ä€😀").get(60, TimeUnit.SECONDS);
                AttoDurableKeyedActorsGuestTest.await(() -> outputs.size() >= 6);
            }
            assertEquals(List.of("m1/0=start,a,", "m1/1=1", "m1/2=true",
                    "m2/0=start,a,ä€😀,", "m2/1=2", "m2/2=false"), List.copyOf(outputs));
            var saved = sqlite.activate(new DurableActorStore.Address("tenant", "test", "Ledger", "k")).snapshot();
            assertEquals(SCHEMA, saved.codeGeneration());
            assertEquals(STATE, hex.formatHex(saved.encodedState()));
            assertEquals(MESSAGE, hex.formatHex(AttoDurableKeyedActorsV1.encode("ä€😀")));
        } finally {
            storage.shutdown();
            contexts.forEach(context -> context.close(true));
        }
    }
}
