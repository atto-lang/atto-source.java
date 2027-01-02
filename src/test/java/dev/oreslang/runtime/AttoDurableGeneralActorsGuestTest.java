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

    private static final String ENUM_SCHEMA = "state:f5afa2eb362b005f6a529f2ff4c7314414f2ebb190ce4c51de08ac5a9359f884";
    private static final String ENUM_DESCRIPTOR = "atto.actor.state.v1|Gauge|0:unit:Unit#7aedffe574b6d1560accc79212ce685f:mut|1:lev"
            + "el:Level#0e08c845c9ce0f634afa9cd85473e46d:mut|";
    private static final List<String> ENUM_STATES = List.of(
            "4154544F41533031000000020004756E6974040004466F6F7400056C6576656C04000448696768010000000000000002040004466F6F74",
            "4154544F41533031000000020004756E6974040004466F6F7400056C6576656C0400054E616D656402010300000009C3A4E282ACF09F9880");

    @Test
    void enumsAreStoredAsOnDotnet() throws Exception {
        String source = Files.readString(Path.of("src/test/resources/durable-general-actors/gauge.atto"));
        List<Context> contexts = new ArrayList<>();
        ExecutorService storage = Executors.newFixedThreadPool(2);
        var outputs = new ConcurrentLinkedQueue<String>();
        HexFormat hex = HexFormat.of().withUpperCase();
        try (var sqlite = SqliteDurableActorStore.open(folder.resolve("actors.db"))) {
            var nodes = List.of(AttoDurableKeyedActorsGuestTest.link(contexts, "a", source));
            List<List<String>> keys = List.of(List.of("up", "up"), List.of("up", "ä€😀"));
            try (var table = new AttoDurableKeyedActorsV1(sqlite, storage, "tenant", "test", "Gauge",
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), 4, nodes,
                    (key, id, value) -> outputs.add(key + " " + id + "=" + value), null)) {
                int expected = 0;
                for (int k = 0; k < keys.size(); k++) {
                    for (int m = 0; m < 2; m++) table.tell("k" + k, "m" + m, keys.get(k).get(m)).get(60, TimeUnit.SECONDS);
                    int all = expected += 4;
                    AttoDurableKeyedActorsGuestTest.await(() -> outputs.size() >= all);
                }
            }
            assertEquals(List.of("k0 m0/0=0", "k0 m0/1=high", "k0 m1/0=1", "k0 m1/1=high",
                    "k1 m0/0=0", "k1 m0/1=high", "k1 m1/0=1", "k1 m1/1=ä€😀"), List.copyOf(outputs));
            for (int k = 0; k < keys.size(); k++) {
                var saved = sqlite.activate(new DurableActorStore.Address("tenant", "test", "Gauge", "k" + k)).snapshot();
                assertEquals(ENUM_SCHEMA, saved.codeGeneration());
                assertEquals(ENUM_STATES.get(k), hex.formatHex(saved.encodedState()));
            }
            assertEquals(ENUM_DESCRIPTOR, sqlite.stateDescription(ENUM_SCHEMA));
        } finally {
            storage.shutdown();
            contexts.forEach(context -> context.close(true));
        }
    }
}
