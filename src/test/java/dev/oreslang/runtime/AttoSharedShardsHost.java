package dev.oreslang.runtime;

import org.graalvm.polyglot.Context;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

/**
 * One of several processes that share the shards of a saved actor. It tells messages and runs those of
 * its shards until it is killed. It says which it tries ("?key text") and which were accepted ("!key text").
 *
 * <p>Arguments: NAME FILE, or NAME and another store of {@link AttoTestStores}. The test of atto-source.net, {@code --shared-with}, starts it beside its own
 * processes on the same file, kills and freezes them, and checks that every message ran once and in order.</p>
 */
final class AttoSharedShardsHost {
    public static void main(String[] args) throws Exception {
        List<Context> contexts = new ArrayList<>();
        String source = Files.readString(Path.of(AttoSharedShardsHost.class.getResource("/durable-general-actors/ledger.atto").toURI()));
        PrintStream says = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true);
        var table = new AttoDurableKeyedActorsV1(AttoTestStores.open(args[1]), Executors.newFixedThreadPool(2),
                "tenant", "test", "Ledger", ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), 8,
                List.of(AttoDurableKeyedActorsGuestTest.link(contexts, "a", source)), (key, id, value) -> { }, null)
                .share(args[0], Duration.ofMillis(500));
        var senders = Executors.newFixedThreadPool(5);
        for (long n = 0; ; n += 5) {
            for (var told : LongStream.range(n, n + 5).mapToObj(one -> CompletableFuture.runAsync(() -> tell(table, says, args[0], one), senders)).toList())
                told.get(60, TimeUnit.SECONDS); // they may share a save
            table.shareShards().get(60, TimeUnit.SECONDS);
            for (int shard : table.shards()) if (table.hasStoppedKeys(shard)) throw new IllegalStateException("a key stopped");
        }
    }

    private static void tell(AttoDurableKeyedActorsV1 table, PrintStream says, String name, long n) {
        String key = "k" + n % 5, text = name + "." + n;
        says.print("?" + key + " " + text + "\n");
        says.flush();
        var status = table.tell(key, text, text).orTimeout(60, TimeUnit.SECONDS).join();
        if (status != AttoDurableKeyedActorsV1.Status.OK) throw new IllegalStateException(text + ": " + status);
        says.print("!" + key + " " + text + "\n");
        says.flush();
    }
}
