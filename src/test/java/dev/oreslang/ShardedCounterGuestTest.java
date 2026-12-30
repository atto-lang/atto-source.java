package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ShardedCounter;
import dev.oreslang.stdlib.CoreLibrarySources;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
final class ShardedCounterGuestTest {
    @Test
    void packagedCounterUnitsMatchTheSharedSources() throws Exception {
        for (String unit : new String[]{"core/counter_math", "std/sharded_counter"}) {
            var registered = CoreLibrarySources.libraryUnit("atto." + unit);
            assertEquals(registered, CoreLibrarySources.libraryUnit(unit));
            assertEquals(Files.readString(Path.of("vendor/atto-stdlib/upstream/stdlib", unit + ".atto")),
                    CoreLibrarySources.librarySource(registered));
        }
    }

    @Test
    void sampledCellsKeepTheirTypesAndRejectInvalidIndices() throws Exception {
        assertEquals("9223372036854775807|1.25", run(main("""
                val requests = new ShardedCounter<int>(1);
                requests.add(9223372036854775807);
                stdio.stdout.write(requests.load_shard(0));
                stdio.stdout.write("|");
                val weights = new ShardedCounter<float>(1);
                weights.add(1.25);
                stdio.stdout.write(weights.load_shard(0));
                """), "STDOUT,SHARED_MEMORY"));
        for (String index : new String[]{"-1", "1", "4294967296"}) {
            PolyglotException failure = assertThrows(PolyglotException.class,
                    () -> run(main("val c = new ShardedCounter<int>(1); c.load_shard(" + index + ");"),
                            "STDOUT,SHARED_MEMORY"));
            assertTrue(failure.getMessage().contains("shard index out of bounds"), failure::getMessage);
        }
    }

    @Test
    void guestTasksShareTheCounterAndKeepTheirCountsAfterShrink() throws Exception {
        String program = """
                pub async fnc main(): void {
                  val counter = new ShardedCounter<int>(8);
                  stdio.stdout.write(counter.value());
                  stdio.stdout.write("|");
                  val Future<void> left = cpu task {
                    for (let i = 0; i < 4000; i = i + 1) {
                      counter.add(3);
                    }
                    return;
                  };
                  val Future<void> right = cpu task {
                    for (let i = 0; i < 4000; i = i + 1) {
                      counter.add(-1);
                    }
                    return;
                  };
                  await left;
                  await right;
                  counter.set_parallelism(1);
                  counter.add(42);
                  stdio.stdout.write(counter.value());
                  return;
                }
                """;
        assertEquals("0|8042", run(program, "STDOUT,SHARED_MEMORY"));
    }

    @Test
    void guestCounterWrapsIntegerArithmeticAndSumsFloatingPointDeltas() throws Exception {
        assertEquals("-9223372036854775808|3.75", run(main("""
                val wide: ShardedCounter<int> = new ShardedCounter<int>();
                wide.add(9223372036854775807);
                wide.add(1);
                stdio.stdout.write(wide.value());
                stdio.stdout.write("|");
                val weights = new ShardedCounter<float>(2);
                weights.add(4.25);
                weights.add(-0.5);
                stdio.stdout.write(weights.value());
                """), "STDOUT,SHARED_MEMORY"));
    }

    @Test
    void rejectsInvalidTypesAndMissingCapability() {
        for (String statements : new String[] {
                "val c = new ShardedCounter<String>();",
                "val c = new ShardedCounter<int>(true);",
                "val c = new ShardedCounter<int>(); c.add(1.5);",
                "val c = new ShardedCounter<float>(); c.value(1);",
                "val c = new ShardedCounter<int>(); c.reset();"
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(main(statements)), statements);
        }
        PolyglotException denial = assertThrows(PolyglotException.class,
                () -> run(main("val c = new ShardedCounter<int>();"), "STDOUT"));
        assertTrue(denial.getMessage().contains("SHARED_MEMORY"), denial::getMessage);
        PolyglotException invalid = assertThrows(PolyglotException.class,
                () -> run(main("val c = new ShardedCounter<int>(0);"), "STDOUT,SHARED_MEMORY"));
        assertTrue(invalid.getMessage().contains("ShardedCounter parallelism"), invalid::getMessage);
    }

    @Test
    void counterHandleCannotTravelInActorMailOrSharedMutexPayloads() {
        IllegalArgumentException actor = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("""
                        actor fnc accept(ShardedCounter<int> counter): void { return; }
                        """));
        assertTrue(actor.getMessage().contains("across an actor boundary"), actor::getMessage);
        IllegalArgumentException mutex = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(main("""
                        val counter = new ShardedCounter<int>();
                        val lock = SharedMutex.new(counter);
                        """)));
        assertTrue(mutex.getMessage().contains("shared-safe"), mutex::getMessage);
    }

    @Test
    void sharedCellsSurviveConcurrentGrowthAndShrink() throws Exception {
        ShardedCounter counter = new ShardedCounter(false, 8);
        ShardedCounter floating = new ShardedCounter(true, 8);
        // Use a nonzero slot so this fails if shrink only sums active shards.
        Runnable seed = () -> { counter.addLong(42); floating.addDouble(1.5); };
        Thread writer = Thread.ofPlatform().unstarted(seed);
        while (writer.threadId() % 8 == 0) writer = Thread.ofPlatform().unstarted(seed);
        writer.start();
        writer.join();
        counter.setParallelism(1);
        floating.setParallelism(1);
        assertEquals(8, counter.retainedShards());
        assertEquals(8, floating.retainedShards());
        assertEquals(42, counter.longValue());
        assertEquals(1.5, floating.doubleValue());

        int workers = 8;
        int updates = 50_000;
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(workers + 1)) {
            var writes = new ArrayList<Future<?>>();
            for (int i = 0; i < workers; i++) {
                writes.add(pool.submit(() -> {
                    start.await();
                    for (int j = 0; j < updates; j++) {
                        counter.addLong(1);
                        floating.addDouble(0.5);
                    }
                    return null;
                }));
            }
            var resize = pool.submit(() -> {
                start.await();
                for (int width = 8; width <= 128; width++) {
                    counter.setParallelism(width);
                    floating.setParallelism(width);
                    long sampled = counter.longValue();
                    assertTrue(sampled >= 42 && sampled <= 42L + workers * updates);
                    counter.setParallelism(1);
                    floating.setParallelism(1);
                }
                return null;
            });
            start.countDown();
            for (var write : writes) write.get(15, TimeUnit.SECONDS);
            resize.get(15, TimeUnit.SECONDS);
        }
        assertEquals(42L + workers * updates, counter.longValue());
        assertEquals(128, counter.retainedShards());
        assertEquals(128, floating.retainedShards());
        assertEquals(1.5 + workers * updates / 2.0, floating.doubleValue());
        assertThrows(IllegalArgumentException.class, () -> counter.setParallelism(Long.MAX_VALUE));
        assertEquals(42L + workers * updates, counter.longValue());
    }

    private static String main(String statements) {
        return "pub fnc main(): void { " + statements + " return; }";
    }

    private static String run(String code, String capabilities) throws Exception {
        var output = new ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .arguments(OresLanguage.ID, new String[]{"--ores-capabilities=" + capabilities})
                .out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, code, "sharded-counter.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
