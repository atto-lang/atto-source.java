package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.AttoActorStateFields.Kind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** int/bool source-actor state in the actor's own native heap (atto-spec ch. 27 section 1). */
@Timeout(60)
final class AttoActorStateFieldsTest {
    private static final Object UNSET = new Object();

    private static ActorRuntime.ActorContext<Object> contextWith(ActorNativeArena arena) {
        return new ActorRuntime.ActorContext<>() {
            @Override public ActorRuntime.ActorRef<Object> self() { throw new AssertionError(); }
            @Override public ActorRuntime runtime() { throw new AssertionError(); }
            @Override public IsolatePolicy policy() { throw new AssertionError(); }
            @Override public ActorRuntime.ActorKind kind() { throw new AssertionError(); }
            @Override public java.util.Optional<ActorRuntime.ActorMemorySlice> privateMemory() { return java.util.Optional.empty(); }
            @Override public ActorNativeArena heap() {
                if (arena == null) throw new UnsupportedOperationException("no heap");
                return arena;
            }
        };
    }

    private static ActorNativeArena arena(long limit, AtomicBoolean ownTurn, AtomicLong charged) {
        return new ActorNativeArena(limit, () -> {
            if (!ownTurn.get()) throw new SecurityException("not the owning turn");
        }, bytes -> {
            charged.addAndGet(bytes);
            return () -> charged.addAndGet(-bytes);
        });
    }

    @Test
    void wordsKeepExactValuesOrderChargeAndOwnership() {
        var charged = new AtomicLong();
        var ownTurn = new AtomicBoolean(true);
        try (var arena = arena(1024, ownTurn, charged)) {
            Map<String, Object> fields = AttoActorStateFields.create(
                    contextWith(arena), List.of("b", "on", "a"), List.of(Kind.INT, Kind.BOOL, Kind.INT), UNSET);
            assertInstanceOf(AttoActorStateFields.class, fields);
            assertEquals(32L, charged.get(), "one bitmap word and three field words, nothing more");
            assertEquals(List.of("b", "on", "a"), List.copyOf(fields.keySet()), "declaration order");
            for (Object value : fields.values()) assertSame(UNSET, value);

            assertSame(UNSET, fields.put("b", Long.MIN_VALUE));
            assertEquals(Long.MIN_VALUE, fields.put("b", 0L));
            assertEquals(0L, fields.get("b"), "zero is a value, not 'unset'");
            fields.put("on", false);
            assertEquals(false, fields.get("on"));
            assertSame(UNSET, fields.get("a"), "a neighbour stays unset");
            fields.put("a", 7);
            assertEquals(7L, fields.get("a"), "a host Integer widens to the guest int");

            assertNull(fields.get("missing"));
            assertFalse(fields.containsKey("missing"));
            assertThrows(IllegalArgumentException.class, () -> fields.put("missing", 1L));
            assertThrows(IllegalStateException.class, () -> fields.put("a", "text"));
            assertThrows(IllegalStateException.class, () -> fields.put("a", null));
            assertThrows(IllegalStateException.class, () -> fields.put("on", 1L));
            assertEquals(7L, fields.get("a"), "a refused store changes nothing");

            ownTurn.set(false);
            assertThrows(SecurityException.class, () -> fields.get("a"));
            assertThrows(SecurityException.class, () -> fields.put("a", 1L));
            ownTurn.set(true);
            ((AttoActorStateFields) fields).close();
            ((AttoActorStateFields) fields).close();
            assertEquals(0L, charged.get(), "refunded exactly once");
            assertThrows(IllegalStateException.class, () -> fields.get("a"));
        }
        assertEquals(0L, charged.get());
    }

    @Test
    void widestLayoutUsesEveryBitmapBitAndWiderOnesStayManaged() {
        var charged = new AtomicLong();
        try (var arena = arena(4096, new AtomicBoolean(true), charged)) {
            List<String> names = IntStream.range(0, 65).mapToObj(i -> "f" + i).toList();
            List<Kind> kinds = names.stream().map(n -> Kind.INT).toList();
            Map<String, Object> widest = AttoActorStateFields.create(
                    contextWith(arena), names.subList(0, 64), kinds.subList(0, 64), UNSET);
            assertInstanceOf(AttoActorStateFields.class, widest);
            for (int i = 0; i < 64; i += 2) widest.put("f" + i, (long) i);
            for (int i = 0; i < 64; i++) {
                assertEquals(i % 2 == 0 ? (Object) (long) i : UNSET, widest.get("f" + i));
            }
            assertInstanceOf(LinkedHashMap.class,
                    AttoActorStateFields.create(contextWith(arena), names, kinds, UNSET));
            assertInstanceOf(LinkedHashMap.class,
                    AttoActorStateFields.create(contextWith(arena), List.of("text"), null, UNSET));
        }
        assertInstanceOf(LinkedHashMap.class, AttoActorStateFields.create(
                contextWith(null), List.of("a"), List.of(Kind.INT), UNSET), "a host without actor heaps");
        try (var tiny = arena(8, new AtomicBoolean(true), charged)) {
            assertThrows(IllegalArgumentException.class, () -> AttoActorStateFields.create(
                    contextWith(tiny), List.of("a"), List.of(Kind.INT), UNSET),
                    "over the heap budget is refused, never moved to the managed heap");
        }
        assertEquals(0L, charged.get());
    }

    private static String counter(String fields, String output, int salt) {
        return """
                define actor Counter as
                  %s
                  on_start(): void {
                    self.count = 5;
                    return;
                  }
                  receive(ActorMail<int> mail): void {
                    self.count = self.count + mail.value + %d;
                    self.send(%s);
                    return;
                  }
                end
                pub routine main(): void { return; }
                """.formatted(fields, salt, output);
    }

    private static long next(ActorRuntime.ActorRef<Object> ref) throws Exception {
        var step = ref.outputs().next().get(10, TimeUnit.SECONDS);
        assertFalse(step.done());
        return assertInstanceOf(Long.class, step.value().value());
    }

    /** Real .atto actors: state is charged to the actor heap and every upgrade frees what it replaces. */
    @Test
    void guestStateIsChargedOnceThroughUpgradesAndRefundedAtStop() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> ref = null;
        ActorRuntime actors = null;
        try {
            String one = "let int count;", two = "let int count;\n  let bool on = true;\n  let int bonus = 1000;";
            List<String> units = List.of(counter(one, "self.count", 0), counter(one, "self.count", 100),
                    counter(two, "self.count + self.bonus", 0), counter(two, "self.count + self.bonus", 100));
            for (int i = 0; i < units.size(); i++) {
                context.eval(Source.newBuilder(OresLanguage.ID, units.get(i), "words-" + i + ".atto").buildLiteral());
            }
            context.enter();
            List<ActorRuntime.ActorCodeExecutor> code = new ArrayList<>();
            try {
                OresContext runtime = OresContext.get(null);
                actors = runtime.actors();
                for (int i = 0; i < units.size(); i++) code.add(runtime.sourceActorExecutor("words-" + i + ".atto"));
            } finally {
                context.leave();
            }
            long idle = actors.actorMemoryBytes();
            ref = actors.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code.get(0), "Counter");
            ref.ready().get(10, TimeUnit.SECONDS);
            assertEquals(idle + 16, actors.actorMemoryBytes(), "bitmap word + count, in the actor heap");
            ref.send(1L);
            assertEquals(6L, next(ref));

            for (int round = 0; round < 40; round++) {
                upgrade(ref, code.get(round % 2 == 0 ? 1 : 0));
                assertEquals(idle + 16, actors.actorMemoryBytes(), "a code-only upgrade frees the old words");
            }
            upgrade(ref, code.get(2));
            assertEquals(idle + 32, actors.actorMemoryBytes(), "three fields after migration, old words freed");
            for (int round = 0; round < 10; round++) upgrade(ref, code.get(round % 2 == 0 ? 3 : 2));
            assertEquals(idle + 32, actors.actorMemoryBytes());
            ref.send(1L);
            assertEquals(1007L, next(ref), "count carried through 51 upgrades: 6 + 1, plus bonus");

            assertNotEquals(ActorUpgrade.Outcome.COMMITTED, outcome(ref, code.get(0)), "dropping fields is refused");
            assertEquals(idle + 32, actors.actorMemoryBytes(), "a refused upgrade leaves no words behind");
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(idle, actors.actorMemoryBytes(), "stopping refunds the state");
        } finally {
            if (ref != null) {
                ref.stop();
                ref.awaitTermination(10, TimeUnit.SECONDS);
            }
            context.close(true);
        }
    }

    private static void upgrade(ActorRuntime.ActorRef<Object> ref, ActorRuntime.ActorCodeExecutor code) throws Exception {
        assertEquals(ActorUpgrade.Outcome.COMMITTED, outcome(ref, code));
    }

    private static ActorUpgrade.Outcome outcome(
            ActorRuntime.ActorRef<Object> ref, ActorRuntime.ActorCodeExecutor code) throws Exception {
        try {
            return ref.upgrade(ActorUpgrade.sourceCheckpoint(code)).get(10, TimeUnit.SECONDS).outcome();
        } catch (IllegalArgumentException | java.util.concurrent.ExecutionException refusedAtRequest) {
            return null;
        }
    }
}
