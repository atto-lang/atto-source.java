package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.nio.file.Files;
import java.nio.file.Path;

import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** The checks of the SQLite store on PostgreSQL, and what only a server can do. */
@EnabledIfSystemProperty(named = AttoTestStores.DATABASE, matches = "jdbc:.+")
final class AttoPostgresKeyedActorsGuestTest extends AttoDurableKeyedActorsGuestTest {
    private final Set<String> schemas = ConcurrentHashMap.newKeySet();

    @Override String where(String name) {
        String schema = AttoTestStores.schema(folder) + "_" + name.replaceAll("\\W", "");
        schemas.add(schema);
        return schema;
    }
    @Override Connection connect() throws Exception { return AttoTestStores.database(where("actors.db")).getConnection(); }
    @Override void sql(String statement) throws Exception { super.sql(statement.replace("durable_", "atto_durable_")); }
    @Override String storedState() throws Exception {
        try (var db = connect(); var row = db.createStatement().executeQuery(
                "SELECT code_generation || '/' || state_version || '/' || upper(encode(state,'hex')) FROM atto_durable_actors")) {
            assertTrue(row.next());
            return row.getString(1);
        }
    }
    /** Only SQLite's store shares transactions. The server writes the commits of several connections together. */
    @Override void savesThatWaitShareATransaction() { }

    @AfterEach void dropTheSchemas() throws Exception {
        for (String schema : schemas)
            try (var db = AttoTestStores.database(schema).getConnection(); var sql = db.createStatement()) {
                sql.execute("DROP SCHEMA " + schema.substring("postgres:".length()) + " CASCADE");
            }
    }

    private static final DurableActorStore.Address A = new DurableActorStore.Address("t", "f", "r", "a"),
            B = new DurableActorStore.Address("t", "f", "r", "b");

    /** b gets a smaller number than a, and is stored later. */
    @Test void messagesThatAreStoredOutOfOrderAreFound() throws Exception {
        var store = AttoTestStores.open(where("actors.db"));
        for (var key : List.of(A, B)) store.bootstrap(key, new DurableActorStore.Snapshot(0, 0, "s", 0, new byte[0]));
        long before = store.arrived("t", "f", "r", 0).last();
        try (Connection late = connect(); var sql = late.createStatement()) {
            late.setAutoCommit(false);
            sql.execute("INSERT INTO atto_durable_inbox (tenant,workflow,run,node,delivery_id,payload,payload_sha256) VALUES ('t','f','r','b','m','x','')");
            long changes = store.changes();
            store.enqueue(A, new DurableActorStore.Inbound("m", new byte[] {1}));
            assertTrue(changes != store.changes());
            var found = store.arrived("t", "f", "r", before);
            assertEquals(List.of("a"), found.keys());
            changes = store.changes();
            late.commit();
            assertTrue(changes != store.changes(), "the end of a transaction is a change");
            assertTrue(store.arrived("t", "f", "r", found.last()).keys().contains("b"));
            assertEquals(List.of(), store.arrived("t", "f", "r", store.arrived("t", "f", "r", 0).last()).keys(), "once");
        }
    }

    /** The one that stopped in the middle of its turn has the shard's row, and then loses it. */
    @Test void aShardIsNotTakenWhileAKeyOfItIsLoaded() throws Exception {
        var store = AttoTestStores.open(where("actors.db"));
        store.bootstrap(A, new DurableActorStore.Snapshot(0, 0, "s", 0, new byte[0]));
        var claim = store.share("t", "f", "r", "p", 1, Duration.ofMillis(100), List.of()).claims().get(0);
        assertEquals(1, store.activate(A, claim).epoch());
        Thread.sleep(150);
        long began = System.nanoTime();
        try (Connection stopped = connect(); var sql = stopped.createStatement()) {
            stopped.setAutoCommit(false);
            sql.execute("SET LOCAL idle_in_transaction_session_timeout='1s'; SELECT 1 FROM atto_durable_shards FOR SHARE");
            assertEquals(2, store.share("t", "f", "r", "q", 1, Duration.ofSeconds(10), List.of()).claims().get(0).epoch());
            assertTrue(System.nanoTime() - began > TimeUnit.MILLISECONDS.toNanos(900), "it waited");
            assertThrows(java.sql.SQLException.class, () -> sql.execute("SELECT 1"));
        } catch (java.sql.SQLException closingALostConnection) { }
        assertThrows(IllegalStateException.class, () -> store.activate(A, claim));
        assertEquals(1, store.activate(A).epoch() - 1, "the refused one changed nothing");
    }

    /**
     * Ends connections, kills processes, and lets some stand still until the others have
     * taken their shards. The command in {@code atto.postgres.crash}, if there is one, kills the server and starts it again.
     */
    @Test void processesAreKilledAndFrozenAndLoseTheirConnections() throws Exception {
        long seed = Long.getLong("atto.durable.seed", System.nanoTime());
        Random random = new Random(seed);
        String store = where("actors.db");
        int rounds = Integer.getInteger("atto.durable.kills", 4), started = 0, frozen = 0, cut = 0, crashed = 0;
        String crash = System.getProperty("atto.postgres.crash", "");
        Queue<String> tried = new ConcurrentLinkedQueue<>(), accepted = new ConcurrentLinkedQueue<>();
        Map<Process, Boolean> working = new ConcurrentHashMap<>();
        List<Process> children = new ArrayList<>();
        var readers = Executors.newCachedThreadPool();
        try {
            for (int round = 0; round < rounds; round++) {
                while (children.size() < 3) children.add(start("p" + started++, store, tried, accepted, working, readers));
                int before = accepted.size();
                await(() -> children.stream().allMatch(child -> !child.isAlive() || working.containsKey(child)) && accepted.size() >= before + 40
                        || children.stream().anyMatch(child -> !child.isAlive()));
                for (Process child : children) assertTrue(child.isAlive(), () -> "a process failed, seed " + seed + "\n" + errors(child));
                Thread.sleep(random.nextInt(50));
                for (int i = random.nextInt(4); i > 0; i--, Thread.sleep(random.nextInt(30)))
                    cut += endConnections();
                if (!crash.isEmpty() && round % 4 == 3) {
                    crashed++;
                    Process command = new ProcessBuilder("sh", "-c", crash).inheritIO().start();
                    assertEquals(0, command.waitFor(), crash);
                }
                Process child = children.get(random.nextInt(children.size()));
                if (random.nextBoolean()) {
                    frozen++;
                    new ProcessBuilder("sh", "-c", "kill -STOP $0; sleep 1.5; kill -CONT $0", Long.toString(child.pid())).start().waitFor();
                } else {
                    child.destroyForcibly().waitFor();
                    children.remove(child);
                }
            }
        } finally {
            for (Process child : children) child.destroyForcibly().waitFor();
            readers.shutdown();
            assertTrue(readers.awaitTermination(30, TimeUnit.SECONDS));
        }

        Map<String, String> ran = new TreeMap<>();
        List<Context> contexts = new ArrayList<>();
        String source = Files.readString(Path.of(AttoSharedShardsHost.class.getResource("/durable-general-actors/ledger.atto").toURI()));
        var workers = Executors.newFixedThreadPool(2);
        try (var table = new AttoDurableKeyedActorsV1(AttoTestStores.open(store), workers, "tenant", "test", "Ledger",
                ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), 8, List.of(link(contexts, "last", source)),
                (key, id, value) -> { if (id.equals("end/0")) ran.put(key, String.valueOf(value)); }, null).share("last", Duration.ofMillis(500))) {
            for (int k = 0; k < 5; k++) table.tell("k" + k, "end", "end").get(60, TimeUnit.SECONDS);
            for (long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60); ran.size() < 5; Thread.sleep(1)) {
                assertTrue(System.nanoTime() < deadline, "the rest runs, seed " + seed);
                table.shareShards().get(60, TimeUnit.SECONDS);
            }
        }
        workers.shutdown();
        for (Context context : contexts) context.close(true);
        for (int k = 0; k < 5; k++) {
            String key = "k" + k + " ";
            List<String> texts = List.of(ran.get("k" + k).split(",")), messages = texts.subList(1, texts.size() - 1);
            String what = key + "seed " + seed;
            assertEquals(messages.size(), Set.copyOf(messages).size(), what + ": no message runs twice");
            assertEquals(List.of(), accepted.stream().filter(line -> line.startsWith(key)).map(line -> line.substring(3))
                    .filter(text -> !messages.contains(text)).toList(), what + ": every accepted message ran");
            assertTrue(tried.stream().filter(line -> line.startsWith(key)).map(line -> line.substring(3)).toList().containsAll(messages), what + ": nothing else ran");
            Map<String, List<Integer>> bySender = new HashMap<>();
            for (String text : messages) bySender.computeIfAbsent(text.split("\\.")[0], s -> new ArrayList<>()).add(Integer.parseInt(text.split("\\.")[1]));
            for (var numbers : bySender.values()) assertEquals(numbers.stream().sorted(Comparator.naturalOrder()).toList(), numbers, what + ": in order");
        }
        System.out.println("ATTO_POSTGRES_KILLS kills=" + (rounds - frozen) + " frozen=" + frozen + " connections_ended=" + cut + " server_crashes=" + crashed
                + " messages=" + accepted.size() + " seed=" + seed);
    }

    private int endConnections() throws Exception {
        try (Connection db = connect(); var rows = db.createStatement().executeQuery("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity"
                + " WHERE datname=current_database() AND pid<>pg_backend_pid()")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private final Map<Process, Path> errors = new ConcurrentHashMap<>();

    private String errors(Process child) {
        try { return Files.readString(errors.get(child)); } catch (java.io.IOException gone) { return gone.toString(); }
    }

    private Process start(String name, String store, Queue<String> tried, Queue<String> accepted, Map<Process, Boolean> working,
                          java.util.concurrent.ExecutorService readers) throws Exception {
        Path said = folder.resolve(name + ".err");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-D" + AttoTestStores.DATABASE + "=" + System.getProperty(AttoTestStores.DATABASE),
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "--enable-native-access=ALL-UNNAMED", "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                AttoSharedShardsHost.class.getName(), name, store).redirectError(said.toFile()).start();
        errors.put(child, said);
        readers.execute(() -> {
            try (var in = child.inputReader()) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.length() < 2) continue;
                    if (line.charAt(0) == '!') working.put(child, true);
                    (line.charAt(0) == '?' ? tried : accepted).add(line.substring(1));
                }
            } catch (java.io.IOException killed) { }
        });
        return child;
    }
}
