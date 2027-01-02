package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** {@code state { }} fields in the actor's own native heap (atto-spec ch. 27 section 1). */
@Timeout(120)
final class AttoSealedStateCellsTest {
    private final AtomicLong charged = new AtomicLong();
    private final AtomicBoolean ownTurn = new AtomicBoolean(true);

    private ActorNativeArena arena(long limit) {
        return new ActorNativeArena(limit, () -> {
            if (!ownTurn.get()) throw new SecurityException("not the owning turn");
        }, bytes -> {
            charged.addAndGet(bytes);
            return () -> charged.addAndGet(-bytes);
        });
    }

    private static void store(AttoSealedStateCells cells, int field, Object value) {
        cells.store(new int[] {field}, new Object[] {value});
    }

    @Test
    void aFailedStepIsUndoneAndItsRegionsAreReused() {
        try (var arena = arena(1 << 20)) {
            var cells = new AttoSealedStateCells(arena, new Object[] {1L, "", "ab"});
            cells.trackSteps();
            String longer = "x".repeat(300);
            cells.writeInt(0, 2);
            store(cells, 1, "first");
            store(cells, 2, longer);
            store(cells, 2, "");
            cells.rollbackStep();
            assertEquals(1L, cells.readInt(0));
            assertEquals("", cells.readText(1));
            assertEquals("ab", cells.readText(2));

            cells.writeInt(0, 3);
            store(cells, 2, longer);
            cells.commitStep();
            cells.rollbackStep();
            assertEquals(3L, cells.readInt(0), "a commit is final");
            assertEquals(longer, cells.readText(2));

            for (int i = 0; i < 3; i++) { store(cells, 2, "y".repeat(300)); cells.commitStep(); }
            long settled = charged.get();
            for (int i = 0; i < 1_000; i++) {
                store(cells, 2, (i % 2 == 0 ? "a" : "b").repeat(300));
                if (i % 3 == 0) cells.rollbackStep(); else cells.commitStep();
            }
            assertEquals(settled, charged.get(), "steps reuse two regions per field");
            cells.close();
            assertEquals(0, charged.get());
        }
    }

    @Test
    void valuesAreExactChargedAndReadableOnlyOnTheOwnTurn() {
        try (var arena = arena(1 << 20)) {
            var cells = new AttoSealedStateCells(arena, new Object[] {Long.MIN_VALUE, true, "", "ab"});
            assertEquals(4 * 8 + 16, charged.get(), "four cells and one small text region");
            assertEquals(Long.MIN_VALUE, cells.readInt(0));
            assertTrue(cells.readBool(1));
            assertEquals("", cells.readText(2));
            assertEquals("ab", cells.readText(3));

            store(cells, 0, -1L);
            store(cells, 1, false);
            for (String text : List.of("\u00ff\u0000z", "\u0100", "héllo \ud83d\ude00", "\ud800 unpaired \udc00", "",
                    "x".repeat(65_536), "\u20ac".repeat(65_536), "a")) {
                store(cells, 2, text);
                assertEquals(text, cells.readText(2));
                assertEquals("ab", cells.readText(3), "a neighbour is untouched");
            }
            assertEquals(-1L, cells.readInt(0));
            assertFalse(cells.readBool(1));
            assertThrows(IllegalArgumentException.class, () -> store(cells, 2, "x".repeat(65_537)));
            assertEquals("a", cells.readText(2));

            ownTurn.set(false);
            assertThrows(SecurityException.class, () -> cells.readInt(0));
            assertThrows(SecurityException.class, () -> cells.readText(2));
            assertThrows(SecurityException.class, () -> store(cells, 0, 9L));
            ownTurn.set(true);
            assertEquals(-1L, cells.readInt(0), "the refused store changed nothing");
            cells.close();
            cells.close();
            assertEquals(0, charged.get(), "refunded exactly once");
            assertThrows(IllegalStateException.class, () -> cells.readInt(0));
        }
        assertEquals(0, charged.get());
    }

    /** Offsets are never reissued, so rewriting a String must not keep allocating. */
    @Test
    void rewritingTextDoesNotUseUpTheActorsOffsets() {
        try (var arena = arena(1 << 20)) {
            var cells = new AttoSealedStateCells(arena, new Object[] {""});
            for (int i = 0; i < 200_000; i++) store(cells, 0, "x".repeat(i % 100));
            for (int length = 1; length <= 65_536; length += 97) store(cells, 0, "\u20ac".repeat(length));
            try (var next = arena.region(8)) {
                assertTrue(next.nativeOffset() < 2 * 131_072 + 64, () -> "next offset " + next.nativeOffset());
            }
            assertEquals(8 + 131_072, charged.get(), "only the largest text region is still held");
        }
    }

    @Test
    void aStoreThatDoesNotFitChangesNoField() {
        try (var arena = arena(256)) {
            var cells = new AttoSealedStateCells(arena, new Object[] {1L, "one", "uno"});
            long before = charged.get();
            assertThrows(IllegalArgumentException.class, () -> cells.store(
                    new int[] {0, 1, 2}, new Object[] {2L, "x".repeat(60), "y".repeat(200)}));
            assertEquals(before, charged.get(), "the text region staged for the first String is refunded");
            assertEquals(1L, cells.readInt(0));
            assertEquals("one", cells.readText(1));
            assertEquals("uno", cells.readText(2));
            cells.store(new int[] {2, 0, 1}, new Object[] {"z".repeat(60), 3L, "three"});
            assertEquals(3L, cells.readInt(0));
            assertEquals("three", cells.readText(1));
            assertEquals("z".repeat(60), cells.readText(2));
        }
        try (var arena = arena(64)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new AttoSealedStateCells(arena, new Object[] {"fits", "x".repeat(100)}));
            assertEquals(0, charged.get(), "a refused state leaves nothing behind");
        }
    }

    private static Map<String, Object> fields(long count, String name) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("count", count);
        fields.put("name", name);
        return fields;
    }

    /** What a hot upgrade does: build the new state, then retire the old one, or give up and keep it. */
    @Test
    void twoStatesOfOneActorAreIndependentAndARefusedOneLeavesTheOldReadable() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var failure = new AtomicReference<Throwable>();
            var retained = new AtomicReference<SealedActorStateRegion>();
            long idle = runtime.actorMemoryBytes();
            IsolatePolicy developer = IsolatePolicy.developer();
            var actor = runtime.<Integer>spawnShared(new IsolatePolicy(developer.capabilities(), 16L << 20,
                    developer.maxMailboxMessages(), developer.maxWallTime()), () -> (message, context) -> {
                try {
                    var heap = context.heap();
                    var old = SealedActorStateRegion.allocate(fields(1, "old"));
                    var next = SealedActorStateRegion.allocate(fields(2, "new"));
                    old.close();
                    assertTrue(old.isReclaimed());
                    assertEquals(32, heap.committedBytes(), "the old cells and text are freed at once");
                    assertEquals("new2", next.<String>read(v -> v.readString("name") + v.readInt("count")));

                    try (var filler = heap.region((int) (16L << 20) - 32 - 20)) {
                        // The arena limit and the actor charge ledger refuse with different types.
                        assertThrows(RuntimeException.class,
                                () -> SealedActorStateRegion.allocate(fields(3, "x".repeat(64))));
                        assertThrows(RuntimeException.class, () -> next.write(v -> {
                            v.commitScalars(fields(4, "y".repeat(64)));
                            return null;
                        }));
                        assertEquals(32 + filler.capacity(), heap.committedBytes());
                        assertEquals("new2", next.<String>read(v -> v.readString("name") + v.readInt("count")));
                    }
                    retained.set(next);
                } catch (Throwable error) {
                    failure.set(error);
                } finally {
                    context.self().stop();
                }
            });
            actor.send(1);
            assertTrue(actor.awaitTermination(10, TimeUnit.SECONDS));
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertEquals(idle, runtime.actorMemoryBytes(), "the heap freed the state that was still live");
            retained.get().close();
            assertTrue(retained.get().isReclaimed(), "closing after the heap is gone is harmless");
        }
    }

    /** A real .atto actor: its state is charged to its own heap, follows its text, and is refunded at stop. */
    @Test
    void guestStateLivesInTheActorHeapAndIsRefundedAtStop() throws Exception {
        String source = """
                define actor Names as
                  state { let int count = 40; let bool seen = false; let String last = "none"; }
                  receive(ActorMail<String> mail): void using state.read, state.write {
                    val String next = mail.value;
                    val String previous = self.handle_state(critical-read |s| -> copy!! s.last);
                    self.handle_state(critical-write |s| -> {
                      set s.count <- s.count + 1;
                      set s.seen <- true;
                      set s.last <- next;
                    });
                    self.send(previous);
                    return;
                  }
                end
                pub routine main(): void { return; }
                """;
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        try {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "names.atto").buildLiteral());
            context.enter();
            ActorRuntime actors;
            ActorRuntime.ActorCodeExecutor code;
            try {
                OresContext runtime = OresContext.get(null);
                actors = runtime.actors();
                code = runtime.sourceActorExecutor("names.atto");
            } finally {
                context.leave();
            }
            long idle = actors.actorMemoryBytes();
            var first = actors.spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, "Names");
            var second = actors.spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, "Names");
            first.ready().get(10, TimeUnit.SECONDS);
            second.ready().get(10, TimeUnit.SECONDS);
            assertEquals(idle + 2 * (24 + 16), actors.actorMemoryBytes(), "three cells and the text, per actor");

            String wide = "\u20ac".repeat(1000);
            assertEquals("none", send(first, wide));
            assertEquals("none", send(second, "b"), "the other actor has its own state");
            assertEquals(wide, send(first, "a"));
            assertEquals("a", send(first, "end"));
            first.drain().get(10, TimeUnit.SECONDS);
            second.drain().get(10, TimeUnit.SECONDS);
            assertEquals(idle + 24 + 2048 + 24 + 16, actors.actorMemoryBytes(), "the first text region grew once");

            first.stop();
            second.stop();
            assertTrue(first.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(second.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(idle, actors.actorMemoryBytes());
        } finally {
            context.close(true);
        }
    }

    private static Object send(ActorRuntime.ActorRef<Object> actor, String text) throws Exception {
        actor.send(text);
        return actor.outputs().next().get(10, TimeUnit.SECONDS).value().value();
    }
}
