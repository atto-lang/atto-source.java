package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Actual four-worker histories and independent serial-order oracle. */
final class IncrementalCacheFourWorkerHistoryTest {
    private static final String ID = "src/main.atto";
    private static final Map<String,String> GOOD =
            Map.of(ID, "pub fnc main(): int { return 7; }");
    private static final Map<String,String> BAD =
            Map.of(ID, "pub fnc main(): bool { return 9007199254740993 eq 7.0; }");
    private enum Op { STRICT, LEGACY, CLEAR, REJECT }
    private record Event(Op op, int start, int end, IncrementalCompiler.BuildResult result) {}
    private static IncrementalCompiler.CompiledUnit unit(IncrementalCompiler.BuildResult r) {
        return r.units().get(ID);
    }
    private static boolean observed(IncrementalCompiler.BuildResult r,
            IncrementalCompiler.CompiledUnit existing,
            Set<IncrementalCompiler.CompiledUnit> seen) {
        if (r == null || !r.units().keySet().equals(Set.of(ID))) return false;
        if (existing != null)
            return r.reusedUnits().equals(Set.of(ID)) && r.rebuiltUnits().isEmpty()
                    && r.reparsedUnits().isEmpty() && unit(r) == existing;
        return r.rebuiltUnits().equals(Set.of(ID)) && r.reparsedUnits().equals(Set.of(ID))
                && r.reusedUnits().isEmpty() && !seen.contains(unit(r));
    }

    private static boolean oracle(List<Event> events, int mask,
            IncrementalCompiler.CompiledUnit strict,
            IncrementalCompiler.CompiledUnit legacy,
            Set<IncrementalCompiler.CompiledUnit> seen,
            IncrementalCompiler.BuildResult afterStrict,
            IncrementalCompiler.BuildResult afterLegacy) {
        if (mask == 15) return observed(afterStrict, strict, seen)
                && observed(afterLegacy, legacy, seen) && unit(afterStrict) != unit(afterLegacy);
        for (int i = 0; i < 4; i++) {
            if ((mask & (1 << i)) != 0) continue;
            Event e = events.get(i);
            boolean blocked = false;
            for (int j = 0; j < 4; j++)
                if ((mask & (1 << j)) == 0 && events.get(j).end() < e.start()) blocked = true;
            if (blocked) continue;
            var s = strict;
            var l = legacy;
            Set<IncrementalCompiler.CompiledUnit> nextSeen =
                    Collections.newSetFromMap(new IdentityHashMap<>());
            nextSeen.addAll(seen);
            switch (e.op()) {
                case STRICT -> {
                    if (!observed(e.result(), s, seen)) continue;
                    s = unit(e.result());
                    nextSeen.add(s);
                }
                case LEGACY -> {
                    if (!observed(e.result(), l, seen)) continue;
                    l = unit(e.result());
                    nextSeen.add(l);
                }
                case CLEAR -> { s = null; l = null; }
                case REJECT -> { /* observed rejection is a no-op in the contract */ }
            }
            if (oracle(events, mask | (1 << i), s, l, nextSeen, afterStrict, afterLegacy))
                return true;
        }
        return false;
    }

    @Test void fourWorkersHaveARealTimeConsistentSerialExplanation() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int round = 0; round < 64; round++) {
                var compiler = new IncrementalCompiler();
                var beforeStrict = compiler.compileStrictAtto(GOOD);
                var beforeLegacy = compiler.compile(GOOD);
                assertNotSame(unit(beforeStrict), unit(beforeLegacy));
                var ready = new CountDownLatch(4);
                var start = new CountDownLatch(1);
                var clock = new AtomicInteger();
                var futures = new ArrayList<Future<Event>>();
                for (Op op : Op.values()) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                        int begin = clock.incrementAndGet();
                        IncrementalCompiler.BuildResult result = switch (op) {
                            case STRICT -> compiler.compileStrictAtto(GOOD);
                            case LEGACY -> compiler.compile(GOOD);
                            case CLEAR -> { compiler.clear(); yield null; }
                            case REJECT -> {
                                var error = assertThrows(SourceUnitDiagnosticException.class,
                                        () -> compiler.compileStrictAtto(BAD));
                                assertEquals(ID, error.unitId());
                                assertTrue(error.detail().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"));
                                yield null;
                            }
                        };
                        return new Event(op, begin, clock.incrementAndGet(), result);
                    }));
                }
                try {
                    assertTrue(ready.await(10, TimeUnit.SECONDS));
                } finally {
                    start.countDown();
                }
                var events = new ArrayList<Event>();
                for (var future : futures) events.add(future.get(30, TimeUnit.SECONDS));
                var afterStrict = compiler.compileStrictAtto(GOOD);
                var afterLegacy = compiler.compile(GOOD);
                Set<IncrementalCompiler.CompiledUnit> seen =
                        Collections.newSetFromMap(new IdentityHashMap<>());
                seen.add(unit(beforeStrict));
                seen.add(unit(beforeLegacy));
                assertTrue(oracle(events, 0, unit(beforeStrict), unit(beforeLegacy),
                        seen, afterStrict, afterLegacy), "nonlinearizable round " + round);
                assertEquals(Set.of(ID), beforeStrict.units().keySet());
                assertEquals(Set.of(ID), beforeLegacy.units().keySet());
            }
        }
        System.out.println("INCREMENTAL_FOUR_WORKER_HISTORY_PASS histories=64 calls=256");
    }
}
