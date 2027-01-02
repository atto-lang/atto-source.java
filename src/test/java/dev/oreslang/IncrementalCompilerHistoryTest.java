package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Bounded observed histories of the public compiler API, not a JVM memory-model proof. */
final class IncrementalCompilerHistoryTest {
    private static final String ID = "src/main.atto";
    private enum Op { S1, S2, L1, L2, REJECT, EMPTY_S, EMPTY_L, CLEAR }
    private enum Reply { REBUILD, REUSE, REJECT, EMPTY, CLEAR }
    private record Event(Op op, int start, int end, Reply reply) {}
    private record State(int strict, int legacy) {}
    private record Step(State state, Reply reply) {}

    private static Map<String,String> source(int value) {
        return Map.of(ID, "pub fnc main(): bool { return " + (value == 1 ? "true" : "false") + "; }");
    }

    private static Step spec(State state, Op op) {
        return switch (op) {
            case S1, S2 -> {
                int v = op == Op.S1 ? 1 : 2;
                yield new Step(new State(v, state.legacy), state.strict == v ? Reply.REUSE : Reply.REBUILD);
            }
            case L1, L2 -> {
                int v = op == Op.L1 ? 1 : 2;
                yield new Step(new State(state.strict, v), state.legacy == v ? Reply.REUSE : Reply.REBUILD);
            }
            case REJECT -> new Step(state, Reply.REJECT);
            case EMPTY_S -> new Step(new State(0, state.legacy), Reply.EMPTY);
            case EMPTY_L -> new Step(new State(state.strict, 0), Reply.EMPTY);
            case CLEAR -> new Step(new State(0,0), Reply.CLEAR);
        };
    }

    private static boolean admits(Event[] events, State state, int used) {
        if (used == (1 << events.length) - 1) return true;
        for (int i=0; i<events.length; i++) {
            if ((used & (1 << i)) != 0) continue;
            boolean eligible = true;
            for (int j=0; j<events.length; j++) {
                if ((used & (1 << j)) == 0 && events[j].end < events[i].start) {
                    eligible = false;
                    break;
                }
            }
            if (!eligible) continue;
            Step step = spec(state, events[i].op);
            if (step.reply == events[i].reply && admits(events, step.state, used | (1 << i)))
                return true;
        }
        return false;
    }

    private static Reply run(IncrementalCompiler c, Op op) {
        if (op == Op.CLEAR) { c.clear(); return Reply.CLEAR; }
        if (op == Op.REJECT) {
            var error = assertThrows(SourceUnitDiagnosticException.class,
                    () -> c.compileStrictAtto(Map.of(ID, "pub fnc main(): bool { return 9007199254740993 eq 7.0; }")));
            assertEquals(ID, error.unitId());
            assertTrue(error.detail().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"), error::getMessage);
            return Reply.REJECT;
        }
        boolean strict = op == Op.S1 || op == Op.S2 || op == Op.EMPTY_S;
        boolean empty = op == Op.EMPTY_S || op == Op.EMPTY_L;
        var input = empty ? Map.<String,String>of() : source(op == Op.S1 || op == Op.L1 ? 1 : 2);
        var result = strict ? c.compileStrictAtto(input) : c.compile(input);
        assertEquals(input.keySet(), result.units().keySet());
        if (empty) {
            assertTrue(result.reusedUnits().isEmpty());
            assertTrue(result.rebuiltUnits().isEmpty());
            assertTrue(result.reparsedUnits().isEmpty());
            return Reply.EMPTY;
        }
        if (result.reusedUnits().equals(Set.of(ID))) {
            assertTrue(result.rebuiltUnits().isEmpty());
            assertTrue(result.reparsedUnits().isEmpty());
            return Reply.REUSE;
        }
        assertEquals(Set.of(ID), result.rebuiltUnits());
        assertEquals(Set.of(ID), result.reparsedUnits());
        assertTrue(result.reusedUnits().isEmpty());
        return Reply.REBUILD;
    }

    private static Event observe(IncrementalCompiler c, Op op, AtomicInteger clock) {
        int start = clock.incrementAndGet();
        Reply reply = run(c, op);
        return new Event(op, start, clock.incrementAndGet(), reply);
    }

    @Test
    void realConcurrentHistoriesAdmitAnIndependentSequentialWitness() throws Exception {
        Op[] ops = Op.values();
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i=0; i<64; i++) {
                var c = new IncrementalCompiler();
                var clock = new AtomicInteger();
                var start = new CyclicBarrier(2);
                Op a = ops[i % 8], b = ops[i / 8];
                Op d = ops[(i * 3 + 1) % 8], e = ops[(i / 8 + 5) % 8];
                var f1 = pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return new Event[]{observe(c,a,clock), observe(c,d,clock)};
                });
                var f2 = pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return new Event[]{observe(c,b,clock), observe(c,e,clock)};
                });
                var x = f1.get(30, TimeUnit.SECONDS);
                var y = f2.get(30, TimeUnit.SECONDS);
                // Final non-overlapping observations constrain both committed profiles.
                Event[] history = {x[0],x[1],y[0],y[1],
                        observe(c,Op.S1,clock),observe(c,Op.L1,clock)};
                assertTrue(admits(history,new State(0,0),0), () -> Arrays.toString(history));
            }
        }
    }

    @Test
    void independentCheckerRejectsImpossibleHistories() {
        assertFalse(admits(new Event[]{
                new Event(Op.S1,1,2,Reply.REBUILD),new Event(Op.L1,3,4,Reply.REUSE)
        },new State(0,0),0), "profile aliasing");
        assertFalse(admits(new Event[]{
                new Event(Op.S1,1,2,Reply.REBUILD),new Event(Op.REJECT,3,4,Reply.REJECT),
                new Event(Op.S1,5,6,Reply.REBUILD)
        },new State(0,0),0), "failed publication");
        assertFalse(admits(new Event[]{
                new Event(Op.S1,1,2,Reply.REBUILD),new Event(Op.EMPTY_L,3,4,Reply.EMPTY),
                new Event(Op.S1,5,6,Reply.REBUILD)
        },new State(0,0),0), "cross-profile eviction");
        assertFalse(admits(new Event[]{
                new Event(Op.S1,1,3,Reply.REBUILD),new Event(Op.S1,2,4,Reply.REBUILD)
        },new State(0,0),0), "two stale reads");
        assertTrue(admits(new Event[]{
                new Event(Op.S1,1,3,Reply.REBUILD),new Event(Op.S1,2,4,Reply.REUSE)
        },new State(0,0),0));
    }
}
