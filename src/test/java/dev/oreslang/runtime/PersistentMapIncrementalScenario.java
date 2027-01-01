package dev.oreslang.runtime;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.Map;
import java.util.Random;

/**
 * Host-only reference workload, not an Atto source API or guest AOT test.
 * An endpoint is eligible when its nonnegative capacity is at least 20.
 * Derived state is the eligible endpoint map plus its exact total capacity.
 * No routing protocol, infrastructure side effects or actor authority.
 * OpenAI ChatGPT GPT-6.2.
 */
public final class PersistentMapIncrementalScenario {
    private record Snapshot(long version, long epoch, PersistentActorMap input,
                            PersistentActorMap desired, long total) {}
    // In this fixture only, null is a deletion; a zero capacity is a real input.
    private record Edit(String key, Long capacity) {}
    private record Applied(Snapshot snapshot, int evaluatedKeys) {}
    private static final class Rejected extends RuntimeException {
        Rejected(String reason) { super(reason); }
    }

    private static Snapshot empty(long epoch) {
        return new Snapshot(0, epoch, PersistentActorMap.empty(),
                PersistentActorMap.empty(), 0);
    }

    private static long eligible(Long capacity) {
        return capacity != null && capacity >= 20 ? capacity : 0;
    }

    // Pure staged transition. Caller owns publication; version/epoch equality
    // is not authentication and does not implement a concurrent actor commit.
    private static Applied apply(Snapshot base, long version, long epoch,
                                 List<Edit> edits, int budget, boolean cancelled) {
        if (cancelled || version != base.version || epoch != base.epoch)
            throw new Rejected("stale or cancelled");
        if (budget < 0 || edits.size() > budget) throw new Rejected("budget");
        var seen = new HashSet<String>();
        for (Edit e : edits) {
            if (e.key == null || e.key.isEmpty() || !seen.add(e.key)
                    || (e.capacity != null && e.capacity < 0))
                throw new Rejected("invalid or duplicate edit");
        }
        var input = base.input;
        var desired = base.desired;
        // Exact temporary arithmetic avoids order-dependent intermediate
        // overflow. The final output must fit in signed 64-bit.
        var total = BigInteger.valueOf(base.total);
        int evaluated = 0;
        for (Edit e : edits) {
            Long old = (Long) input.get(e.key);
            long before = eligible(old), after = eligible(e.capacity);
            evaluated++;
            input = e.capacity == null ? input.without(e.key) : input.with(e.key, e.capacity);
            if (before != after) {
                desired = after == 0 ? desired.without(e.key) : desired.with(e.key, after);
                total = total.subtract(BigInteger.valueOf(before)).add(BigInteger.valueOf(after));
            }
        }
        return new Applied(new Snapshot(Math.incrementExact(base.version), epoch,
                input, desired, total.longValueExact()), evaluated);
    }

    private static void check(boolean test, String why) {
        if (!test) throw new AssertionError(why);
    }

    private static void reject(Class<? extends RuntimeException> type, Runnable body) {
        try { body.run(); }
        catch (RuntimeException ex) {
            if (type.isInstance(ex)) return;
            throw ex;
        }
        throw new AssertionError("expected " + type.getSimpleName());
    }

    private static void assertFull(Snapshot s, Map<String, Long> expected) {
        var full = new HashMap<String, Long>();
        BigInteger total = BigInteger.ZERO;
        for (var e : expected.entrySet()) {
            if (e.getValue() >= 20) {
                full.put(e.getKey(), e.getValue());
                total = total.add(BigInteger.valueOf(e.getValue()));
            }
        }
        check(expected.equals(s.input), "input differs from independent map");
        check(full.equals(s.desired), "desired state differs from full recomputation");
        check(total.longValueExact() == s.total, "aggregate differs");
    }

    // White-box test of this HAMT's actual immutable node identity. Reflection
    // is restricted to the Java test; no guest uses reflection or this helper.
    private static Object field(Object target, String name) {
        try {
            var field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError("HAMT test adapter needs updating", ex);
        }
    }

    private static void walk(Object node, Set<Object> nodes) {
        if (node == null || !nodes.add(node)) return;
        switch (node.getClass().getSimpleName()) {
            case "Branch" -> {
                for (Object child : (Object[]) field(node, "children")) walk(child, nodes);
            }
            case "Collision" -> {
                for (Object child : (Object[]) field(node, "leaves")) walk(child, nodes);
            }
            case "Leaf" -> { }
            default -> throw new AssertionError("unknown HAMT node");
        }
    }

    private static Set<Object> nodes(PersistentActorMap map) {
        Set<Object> result = Collections.newSetFromMap(new IdentityHashMap<>());
        walk(field(map, "root"), result);
        return result;
    }

    private static int assertPathCopy(PersistentActorMap before, PersistentActorMap after) {
        var oldNodes = nodes(before);
        var nextNodes = nodes(after);
        int total = nextNodes.size();
        nextNodes.removeAll(oldNodes);
        int fresh = nextNodes.size();
        // Two edits: at most 7 hash-segment branches, a collision and a leaf per edit.
        // This bounds retained new nodes, NOT total transient allocations or bytes.
        check(fresh > 0 && fresh <= 18 && total - fresh > 900,
                "changed root did not preserve untouched HAMT nodes");
        return fresh;
    }

    public static void run() {
        var initial = new ArrayList<Edit>();
        var expected = new HashMap<String, Long>();
        for (int i = 0; i < 1000; i++) {
            String key = "endpoint-" + i;
            long value = i % 80;
            initial.add(new Edit(key, value));
            expected.put(key, value);
        }
        var base = apply(empty(7), 0, 7, initial, 1000, false).snapshot;
        assertFull(base, expected);
        var left = apply(base, 1, 7, List.of(
                new Edit("endpoint-21", null), new Edit("endpoint-2", 50L)), 2, false);
        var right = apply(base, 1, 7, List.of(
                new Edit("endpoint-21", 79L), new Edit("new", 15L)), 2, false);
        var leftExpected = new HashMap<>(expected);
        leftExpected.remove("endpoint-21"); leftExpected.put("endpoint-2", 50L);
        var rightExpected = new HashMap<>(expected);
        rightExpected.put("endpoint-21", 79L); rightExpected.put("new", 15L);
        assertFull(left.snapshot, leftExpected);
        assertFull(right.snapshot, rightExpected);
        assertFull(base, expected);
        check(left.evaluatedKeys == 2 && right.evaluatedKeys == 2, "work is changed keys");
        int leftFresh = assertPathCopy(base.input, left.snapshot.input);
        int rightFresh = assertPathCopy(base.input, right.snapshot.input);
        var noOp = apply(base, 1, 7, List.of(new Edit("endpoint-21", 21L)), 1, false);
        check(noOp.snapshot.input == base.input && noOp.snapshot.desired == base.desired,
                "semantic no-op preserves both persistent roots");
        reject(Rejected.class, () -> apply(base, 0, 7, List.of(), 0, false));
        reject(Rejected.class, () -> apply(base, 1, 6, List.of(), 0, false));
        reject(Rejected.class, () -> apply(base, 1, 7, List.of(), 0, true));
        reject(Rejected.class, () -> apply(base, 1, 7, initial, 1, false));
        reject(Rejected.class, () -> apply(base, 1, 7,
                List.of(new Edit("x", 20L), new Edit("x", 30L)), 2, false));
        reject(Rejected.class, () -> apply(base, 1, 7,
                List.of(new Edit("x", 20L), new Edit("y", -1L)), 2, false));
        assertFull(base, expected);

        var maximum = apply(empty(7), 0, 7,
                List.of(new Edit("max", Long.MAX_VALUE)), 1, false).snapshot;
        reject(ArithmeticException.class, () -> apply(maximum, 1, 7,
                List.of(new Edit("other", 20L)), 1, false));
        assertFull(maximum, Map.of("max", Long.MAX_VALUE));
        var moved = apply(maximum, 1, 7,
                List.of(new Edit("other", Long.MAX_VALUE), new Edit("max", null)),
                2, false).snapshot;
        assertFull(moved, Map.of("other", Long.MAX_VALUE));
        var maxVersion = new Snapshot(Long.MAX_VALUE, 7, base.input, base.desired, base.total);
        reject(ArithmeticException.class, () -> apply(maxVersion, Long.MAX_VALUE, 7,
                List.of(new Edit("endpoint-21", null)), 1, false));
        assertFull(maxVersion, expected);

        var current = base;
        var oracle = new HashMap<>(expected);
        var random = new Random(81271);
        int edits = 0;
        for (int t = 0; t < 1000; t++) {
            var batch = new ArrayList<Edit>();
            var keys = new HashSet<String>();
            int count = 1 + random.nextInt(5);
            while (batch.size() < count) {
                String key = "endpoint-" + random.nextInt(1300);
                if (!keys.add(key)) continue;
                Long value = random.nextInt(4) == 0 ? null : (long) random.nextInt(120);
                batch.add(new Edit(key, value));
                if (value == null) oracle.remove(key); else oracle.put(key, value);
            }
            var update = apply(current, current.version, 7, batch, 5, false);
            check(update.evaluatedKeys == batch.size(), "unexpected dependency work");
            edits += update.evaluatedKeys;
            current = update.snapshot;
            assertFull(current, oracle);
        }
        // Long-running updates cannot mutate retained parent or sibling roots.
        assertFull(base, expected);
        assertFull(left.snapshot, leftExpected);
        assertFull(right.snapshot, rightExpected);

        // A hash flood part-way through the stage may allocate candidates but
        // must not mutate the published root or expose an incomplete result.
        var collisions = new ArrayList<Edit>();
        for (int n = 0; n < 65; n++) {
            var key = new StringBuilder();
            for (int k = 0; k < 7; k++) key.append((n & (1 << k)) == 0 ? "Aa" : "BB");
            collisions.add(new Edit(key.toString(), 20L));
        }
        var collisionBase = empty(7);
        reject(IllegalArgumentException.class, () -> apply(collisionBase, 0, 7, collisions, 65, false));
        assertFull(collisionBase, Map.of());

        System.out.println("PASS host-only: 1000 endpoints, 1000 batches, " + edits
                + " evaluated keys; new reachable HAMT nodes left/right=" + leftFresh + "/" + rightFresh
                + "; full oracle, siblings, no-op, rejection, overflow, hash flood");
    }

    public static void main(String[] args) { run(); }
}
