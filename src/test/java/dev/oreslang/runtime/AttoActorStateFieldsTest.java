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

/** Source-actor state in the actor's own native heap (atto-spec ch. 27 section 1). */
@Timeout(120)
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
                    contextWith(arena), List.of("b", "on", "a"), List.of(Kind.INT, Kind.BOOL, Kind.INT), UNSET, null);
            assertInstanceOf(AttoActorStateFields.class, fields);
            assertEquals(32L, charged.get(), "one bitmap word and three field words, nothing more");
            assertEquals(List.of("b", "on", "a"), List.copyOf(fields.keySet()), "declaration order");
            for (Object value : fields.values()) assertSame(UNSET, value);

            assertNull(fields.put("b", Long.MIN_VALUE));
            assertEquals(Long.MIN_VALUE, fields.get("b"));
            fields.put("b", 0L);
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
    void manyFieldsUseEveryBitmapBitAndASecondWord() {
        var charged = new AtomicLong();
        try (var arena = arena(4096, new AtomicBoolean(true), charged)) {
            for (int count : new int[] {1, 63, 64, 65, 129}) {
                List<String> names = IntStream.range(0, count).mapToObj(i -> "f" + i).toList();
                var fields = (AttoActorStateFields) AttoActorStateFields.create(
                        contextWith(arena), names, names.stream().map(n -> Kind.INT).toList(), UNSET, null);
                assertEquals(8L * ((count + 63) / 64 + count), charged.get());
                for (int i = 0; i < count; i += 2) fields.put("f" + i, (long) -i);
                for (int i = 0; i < count; i++) {
                    assertEquals(i % 2 == 0 ? (Object) (long) -i : UNSET, fields.get("f" + i), count + "/" + i);
                }
                fields.close();
                assertEquals(0L, charged.get());
            }
        }
    }

    @Test
    void onlyAnActorWithoutHeapFieldsOrHeapKeepsAJavaMap() {
        var charged = new AtomicLong();
        try (var arena = arena(4096, new AtomicBoolean(true), charged)) {
            assertInstanceOf(LinkedHashMap.class, AttoActorStateFields.create(
                    contextWith(arena), List.of("a", "b"), List.of(Kind.OBJECT, Kind.OBJECT), UNSET, null));
            assertInstanceOf(LinkedHashMap.class,
                    AttoActorStateFields.create(contextWith(arena), List.of(), List.of(), UNSET, null));
        }
        assertInstanceOf(LinkedHashMap.class, AttoActorStateFields.create(
                contextWith(null), List.of("a"), List.of(Kind.INT), UNSET, null), "a host without actor heaps");
        try (var tiny = arena(8, new AtomicBoolean(true), charged)) {
            assertThrows(IllegalArgumentException.class, () -> AttoActorStateFields.create(
                    contextWith(tiny), List.of("a"), List.of(Kind.INT), UNSET, null),
                    "over the heap budget is refused, never moved to the managed heap");
        }
        assertEquals(0L, charged.get());
    }

    @Test
    void textAndFloatsStayInTheHeapNextToAnObjectField() {
        var charged = new AtomicLong();
        var ownTurn = new AtomicBoolean(true);
        try (var arena = arena(1 << 20, ownTurn, charged)) {
            var fields = (AttoActorStateFields) AttoActorStateFields.create(contextWith(arena),
                    List.of("name", "items", "ratio", "count"),
                    List.of(Kind.TEXT, Kind.OBJECT, Kind.FLOAT, Kind.INT), UNSET, null);
            assertEquals(32L, charged.get(), "an object field takes no heap word");
            for (Object value : fields.values()) assertSame(UNSET, value);

            for (String text : List.of("", "plain", "caf\u00e9", "\u4f60\u597d \ud83d\ude00", "\ud800 alone", "x".repeat(100_000), "")) {
                fields.put("name", text);
                assertEquals(text, fields.get("name"));
            }
            List<String> items = new ArrayList<>(List.of("one"));
            fields.put("items", items);
            assertSame(items, fields.get("items"), "an object field keeps its reference");
            for (double number : new double[] {0.0, -0.0, 1.5, Double.MIN_VALUE, Double.NEGATIVE_INFINITY, Double.NaN}) {
                fields.put("ratio", number);
                assertEquals(number, fields.get("ratio"));
            }
            fields.put("count", 3L);
            assertEquals(List.of("name", "items", "ratio", "count"), List.copyOf(fields.keySet()));
            assertThrows(IllegalStateException.class, () -> fields.put("name", 1L));
            assertThrows(IllegalStateException.class, () -> fields.put("ratio", 1L));
            assertThrows(IllegalStateException.class, () -> fields.put("name", null));

            long settled = charged.get();
            long taken = arena.allocatedBytes();
            for (int i = 0; i < 100_000; i++) fields.put("name", "message " + i);
            assertEquals("message 99999", fields.get("name"));
            assertEquals(settled, charged.get());
            assertEquals(taken, arena.allocatedBytes(), "a rewritten text takes no new heap offsets");

            assertThrows(IllegalArgumentException.class, () -> fields.put("name", "y".repeat(1 << 20)));
            assertEquals("message 99999", fields.get("name"), "a refused text changes nothing");
            ownTurn.set(false);
            assertThrows(SecurityException.class, () -> fields.get("name"));
            ownTurn.set(true);
            fields.close();
            assertEquals(0L, charged.get());
            assertThrows(IllegalStateException.class, () -> fields.get("name"));
            assertThrows(IllegalStateException.class, () -> fields.get("items"));
        }
    }

    /** A codec for a List of Longs; it refuses everything else. */
    private static final AttoActorStateFields.ValueCodec LONGS = new AttoActorStateFields.ValueCodec() {
        @Override public byte[] encode(Object value) {
            if (!(value instanceof List<?> list) || !list.stream().allMatch(Long.class::isInstance)) return null;
            var out = java.nio.ByteBuffer.allocate(8 * list.size());
            list.forEach(number -> out.putLong((Long) number));
            return out.array();
        }
        @Override public Object decode(byte[] bytes) {
            return IntStream.range(0, bytes.length / 8)
                    .mapToObj(i -> java.nio.ByteBuffer.wrap(bytes).getLong(8 * i)).toList();
        }
    };

    @Test
    void aValueFieldMovesBetweenTheHeapAndAJavaReference() {
        var charged = new AtomicLong();
        try (var arena = arena(1 << 12, new AtomicBoolean(true), charged)) {
            assertThrows(NullPointerException.class, () -> AttoActorStateFields.create(
                    contextWith(arena), List.of("v"), List.of(Kind.VALUE), UNSET, null));
            var fields = (AttoActorStateFields) AttoActorStateFields.create(
                    contextWith(arena), List.of("v", "n"), List.of(Kind.VALUE, Kind.INT), UNSET, LONGS);
            assertSame(UNSET, fields.get("v"));
            assertThrows(IllegalStateException.class, () -> fields.put("v", UNSET));
            List<Long> numbers = new ArrayList<>(List.of(1L, 2L, 3L));
            fields.put("v", numbers);
            assertEquals(numbers, fields.get("v"));
            assertNotSame(numbers, fields.get("v"), "the heap holds the bytes, not the Java object");
            assertEquals(24 + 32, charged.get(), "three words, and 24 bytes in a region of 32");

            Object refused = new Object();
            fields.put("v", refused);
            assertSame(refused, fields.get("v"), "a value the codec refuses keeps its reference");
            assertEquals(24 + 32, charged.get());
            fields.put("v", List.of());
            assertEquals(List.of(), fields.get("v"));
            fields.put("v", List.of(7L));
            assertEquals(List.of(7L), fields.get("v"));

            assertThrows(IllegalArgumentException.class,
                    () -> fields.put("v", java.util.Collections.nCopies(1000, 1L)), "over the heap budget");
            assertEquals(List.of(7L), fields.get("v"), "a refused value changes nothing");
            fields.close();
            assertEquals(0L, charged.get());
            assertThrows(IllegalStateException.class, () -> fields.get("v"));
            assertThrows(IllegalStateException.class, () -> fields.put("v", refused));
        }
    }

    /** Every plain value type as a field of a real actor: same results, and charged to the actor heap. */
    @Test
    void guestValuesLiveInTheActorHeap() throws Exception {
        String unit = """
                define enum Status as
                  Idle = 1
                  Busy: int = 2
                  Failed: String = 3
                end
                define serial actor Counter as
                  state {
                    let Status status = Status.Idle;
                    let (int, int) point = tuple(1, 2);
                    let Option<String> name = None;
                    let Result<int, String> last = Ok(3);
                  }
                  receive(ActorMail<int> mail): void {
                    val int count = mail.value;
                    val (int, int) before = self.handle_state(critical-read |s| -> s.point);
                    val (int, int) point = tuple(count, before[1] + 10);
                    val Option<String> name = Some("n!");
                    val Status busy = Status.Busy(40);
                    val Status failed = Status.Failed("b\u00e9\u4f60");
                    val Result<int, String> bad = Err("bad");
                    self.handle_state(critical-write |s| -> {
                      if count == 2 do s.status = busy; fi
                      if count == 3 do s.status = failed; fi
                      s.point = point;
                      s.name = name;
                      if count == 3 do s.last = bad; fi
                    });
                    val status = self.handle_state(critical-read |s| -> s.status);
                    val shown = match status over
                      on Status.Idle -> 100,
                      on Status.Busy(n) -> n,
                      on Status.Failed(why) -> why.length
                    end;
                    val (int, int) now = self.handle_state(critical-read |s| -> s.point);
                    val Option<String> named = self.handle_state(critical-read |s| -> s.name);
                    val Result<int, String> last = self.handle_state(critical-read |s| -> s.last);
                    val kept = match last over on Ok(n) -> n, on Err(why) -> why.length + 4 end;
                    self.send(shown * 10000 + now[0] * 1000 + now[1] * 10 + named.unwrap().length + kept);
                    return;
                  }
                end
                pub routine main(): void { return; }
                """;
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> ref = null;
        try {
            List<ActorRuntime.ActorCodeExecutor> code = new ArrayList<>();
            ActorRuntime actors = link(context, code, unit);
            long idle = actors.actorMemoryBytes();
            ref = actors.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code.get(0), "Counter");
            ref.ready().get(10, TimeUnit.SECONDS);
            assertEquals(idle + 40 + 16 + 32 + 16 + 16, actors.actorMemoryBytes(),
                    "five words, and one region each for the enum, the tuple, the option and the result");
            long count = 0;
            for (long expected : new long[] {1_001_000 + 120 + 2 + 3, 402_000 + 220 + 2 + 3, 33_000 + 320 + 2 + 7}) {
                ref.send(++count);
                assertEquals(expected, next(ref));
            }
            ref.drain().get(10, TimeUnit.SECONDS);
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(idle, actors.actorMemoryBytes());
        } finally {
            stopAndClose(ref, context);
        }
    }

    private static String counter(String fields, String output, int salt) {
        return """
                define serial actor Counter as
                  state { %s }
                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.count = 5; });
                    return;
                  }
                  receive(ActorMail<int> mail): void {
                    self.handle_state(critical-write |s| -> { s.count = s.count + mail.value + %d; });
                    self.send(self.handle_state(critical-read |s| -> %s));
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
        try {
            String one = "let int count;", two = "let int count;\n  let bool on = true;\n  let int bonus = 1000;";
            List<ActorRuntime.ActorCodeExecutor> code = new ArrayList<>();
            ActorRuntime actors = link(context, code, counter(one, "s.count", 0), counter(one, "s.count", 100),
                    counter(two, "s.count + s.bonus", 0), counter(two, "s.count + s.bonus", 100));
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
            // The reply arrives before the message's own charge is released.
            ref.drain().get(10, TimeUnit.SECONDS);

            assertNotEquals(ActorUpgrade.Outcome.COMMITTED, outcome(ref, code.get(0)), "dropping fields is refused");
            assertEquals(idle + 32, actors.actorMemoryBytes(), "a refused upgrade leaves no words behind");
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(idle, actors.actorMemoryBytes(), "stopping refunds the state");
        } finally {
            stopAndClose(ref, context);
        }
    }

    /** Text and float fields of a real actor are charged to its heap, and an upgrade carries the text. */
    @Test
    void guestTextStateLivesInTheHeapAndSurvivesAnUpgrade() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> ref = null;
        try {
            String fields = "let int count;\n  let String name = \"caf\u00e9\";";
            List<ActorRuntime.ActorCodeExecutor> code = new ArrayList<>();
            ActorRuntime actors = link(context, code, counter(fields, "s.count + s.name.length", 0)
                            .replace("s.count = s.count + mail.value + 0;",
                                    "s.count = s.count + mail.value; s.name = s.name + \"!\";"),
                    counter(fields, "s.count + s.name.length", 100),
                    counter("let int count;\n  let double ratio = 1.5;\n  let String name = \"ab\";",
                            "s.ratio == 1.5 && s.name == \"ab\" ? s.count : 0", 0));
            long idle = actors.actorMemoryBytes();
            ref = actors.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code.get(0), "Counter");
            ref.ready().get(10, TimeUnit.SECONDS);
            assertEquals(idle + 40, actors.actorMemoryBytes(), "bitmap, count and name words, and 16 bytes of text");
            ref.send(1L);
            assertEquals(6L + 5, next(ref));
            ref.send(1L);
            assertEquals(7L + 6, next(ref));
            ref.drain().get(10, TimeUnit.SECONDS);
            upgrade(ref, code.get(1));
            assertEquals(idle + 40, actors.actorMemoryBytes(), "the old text region is freed");
            ref.send(1L);
            assertEquals(108L + 6, next(ref), "the text is carried: caf\u00e9!!");
            ref.drain().get(10, TimeUnit.SECONDS);
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(idle, actors.actorMemoryBytes());

            ref = actors.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code.get(2), "Counter");
            ref.ready().get(10, TimeUnit.SECONDS);
            assertEquals(idle + 48, actors.actorMemoryBytes());
            ref.send(4L);
            assertEquals(9L, next(ref));
        } finally {
            stopAndClose(ref, context);
        }
    }

    /** The old and new words are both live until publish; if they do not fit, v1 keeps serving. */
    @Test
    void anUpgradeThatDoesNotFitTheHeapRollsBackAndCanBeRetried() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> ref = null;
        try {
            String wide = "let int count;\n  let int a = 1;\n  let int b = 2;\n  let int c = 3;\n  let int d = 4;\n  let int e = 5;";
            List<ActorRuntime.ActorCodeExecutor> code = new ArrayList<>();
            ActorRuntime actors = link(context, code,
                    counter("let int count;", "s.count", 0), counter(wide, "s.count + s.e", 100));
            IsolatePolicy developer = IsolatePolicy.developer();
            IsolatePolicy smallHeap = new IsolatePolicy(developer.capabilities(), 16L * 1024 * 1024,
                    developer.maxMailboxMessages(), developer.maxWallTime());
            long idle = actors.actorMemoryBytes();
            ref = actors.spawnCodeActor(ActorRuntime.ActorKind.SHARED, smallHeap, code.get(0), "Counter");
            ref.ready().get(10, TimeUnit.SECONDS);

            var filler = new java.util.concurrent.atomic.AtomicReference<ActorNativeArena.Region>();
            ActorRuntime.ActorCodeExecutor real = code.get(1);
            var candidate = (ActorRuntime.ActorCodeExecutor) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ActorRuntime.ActorCodeExecutor.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("migrateActorState")) {
                            var heap = java.util.Arrays.stream(args).filter(ActorRuntime.ActorContext.class::isInstance)
                                    .map(ActorRuntime.ActorContext.class::cast).findFirst().orElseThrow().heap();
                            if (filler.get() == null) {
                                // Room for a message, but one word short of the 56 bytes the new state needs.
                                filler.set(heap.region((int) (smallHeap.maxHeapBytes() - heap.committedBytes() - 48)));
                            } else {
                                filler.get().close();
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (java.lang.reflect.InvocationTargetException thrown) {
                            throw thrown.getCause();
                        }
                    });
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, outcome(ref, candidate));
            assertEquals(idle + smallHeap.maxHeapBytes() - 48, actors.actorMemoryBytes(), "nothing extra charged");
            ref.send(1L);
            assertEquals(6L, next(ref), "v1 still serves its own state from a full heap");

            upgrade(ref, candidate);
            assertEquals(idle + 56, actors.actorMemoryBytes());
            ref.send(1L);
            assertEquals(112L, next(ref), "v2 on the carried state once there is room: 6 + 1 + 100, plus e");
        } finally {
            stopAndClose(ref, context);
        }
    }

    @Test
    void aFailedStartupRefundsItsState() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> ref = null;
        try {
            List<ActorRuntime.ActorCodeExecutor> code = new ArrayList<>();
            ActorRuntime actors = link(context, code, counter("let int count;", "s.count", 0)
                    .replace("s.count = 5;", "s.count = 0; s.count = Integer.div_trunc(1, s.count);"));
            long idle = actors.actorMemoryBytes();
            ref = actors.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code.get(0), "Counter");
            var ready = ref.ready();
            assertThrows(Exception.class, () -> ready.get(10, TimeUnit.SECONDS));
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(idle, actors.actorMemoryBytes());
        } finally {
            stopAndClose(ref, context);
        }
    }

    private static ActorRuntime link(
            Context context, List<ActorRuntime.ActorCodeExecutor> code, String... units) {
        for (int i = 0; i < units.length; i++) {
            context.eval(Source.newBuilder(OresLanguage.ID, units[i], "words-" + i + ".atto").buildLiteral());
        }
        context.enter();
        try {
            OresContext runtime = OresContext.get(null);
            for (int i = 0; i < units.length; i++) code.add(runtime.sourceActorExecutor("words-" + i + ".atto"));
            return runtime.actors();
        } finally {
            context.leave();
        }
    }

    private static void stopAndClose(ActorRuntime.ActorRef<Object> ref, Context context) throws Exception {
        try {
            if (ref != null) {
                ref.stop();
                assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS), "actor stopped");
            }
        } finally {
            context.close(true);
        }
    }

    private static void upgrade(ActorRuntime.ActorRef<Object> ref, ActorRuntime.ActorCodeExecutor code) throws Exception {
        assertEquals(ActorUpgrade.Outcome.COMMITTED, outcome(ref, code));
    }

    private static ActorUpgrade.Outcome outcome(
            ActorRuntime.ActorRef<Object> ref, ActorRuntime.ActorCodeExecutor code) throws Exception {
        try {
            return ref.upgrade(ActorUpgrade.source_checkpoint(code).drain_deadline(java.time.Duration.ofSeconds(30)))
                    .get(40, TimeUnit.SECONDS).outcome();
        } catch (IllegalArgumentException | java.util.concurrent.ExecutionException refusedAtRequest) {
            return null;
        }
    }
}
