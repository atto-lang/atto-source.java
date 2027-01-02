package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Actual compiler cache lifecycle checks; not an exhaustive concurrency proof. */
final class StrictImportCacheLifecycleTest {
    private static final String A = "src/a.atto";
    private static final String B = "src/b.atto";
    private static final String C = "src/c.atto";
    private static final Map<String,String> GRAPH = Map.of(
            A, "pub fnc answer(): bool { return true; }",
            B, "import fnc {answer} from \"./a.atto\"; pub fnc client(): bool { return answer(); }",
            C, "pub fnc independent(): bool { return false; }");

    @Test
    void missingDependencyRejectsWithoutEvictionThenCommittedRemovalForcesRebuild() {
        var compiler = new IncrementalCompiler();
        var first = compiler.compileStrictAtto(GRAPH);
        var missing = Map.of(B, GRAPH.get(B), C, GRAPH.get(C));
        var failure = assertThrows(SourceUnitDiagnosticException.class,
                () -> compiler.compileStrictAtto(missing));
        assertEquals(B, failure.unitId());
        assertTrue(failure.detail().contains("relative import './a.atto' from 'src/b.atto' does not resolve to a supplied Oreslang/mixed source unit"),
                failure::getMessage);
        var restored = compiler.compileStrictAtto(GRAPH);
        assertEquals(Set.of(A,B,C), restored.reusedUnits());
        for (String id : GRAPH.keySet())
            assertSame(first.units().get(id), restored.units().get(id));

        var reduced = compiler.compileStrictAtto(Map.of(C, GRAPH.get(C)));
        assertEquals(Set.of(C), reduced.units().keySet());
        assertEquals(Set.of(C), reduced.reusedUnits());
        var reintroduced = compiler.compileStrictAtto(GRAPH);
        assertEquals(Set.of(A,B), reintroduced.rebuiltUnits());
        assertEquals(Set.of(A,B), reintroduced.reparsedUnits());
        assertEquals(Set.of(C), reintroduced.reusedUnits());
        assertNotSame(first.units().get(A), reintroduced.units().get(A));
        assertNotSame(first.units().get(B), reintroduced.units().get(B));
        assertSame(first.units().get(C), reintroduced.units().get(C));
    }

    @Test
    void overlappingStrictAndLegacyTransactionsKeepIndependentCommittedGraphs() throws Exception {
        var compiler = new IncrementalCompiler();
        var legacy = Map.of(A, "pub fnc answer(): bool { return 9007199254740993 eq 7.0; }",
                B, GRAPH.get(B), C, GRAPH.get(C));
        var strictInitial = compiler.compileStrictAtto(GRAPH);
        var legacyInitial = compiler.compile(legacy);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Void> strictTask = () -> {
                start.await(10, TimeUnit.SECONDS);
                for (int i=0; i<16; i++) {
                    var failure = assertThrows(SourceUnitDiagnosticException.class,
                            () -> compiler.compileStrictAtto(legacy));
                    assertEquals(A, failure.unitId());
                    assertTrue(failure.detail().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                            failure::getMessage);
                    var current = compiler.compileStrictAtto(GRAPH);
                    assertEquals(Set.of(A,B,C), current.reusedUnits());
                    for (String id : GRAPH.keySet())
                        assertSame(strictInitial.units().get(id), current.units().get(id));
                }
                return null;
            };
            Callable<Void> legacyTask = () -> {
                start.await(10, TimeUnit.SECONDS);
                for (int i=0; i<16; i++) {
                    var current = compiler.compile(legacy);
                    assertEquals(Set.of(A,B,C), current.reusedUnits());
                    for (String id : legacy.keySet())
                        assertSame(legacyInitial.units().get(id), current.units().get(id));
                }
                return null;
            };
            var strictFuture = pool.submit(strictTask);
            var legacyFuture = pool.submit(legacyTask);
            strictFuture.get(30, TimeUnit.SECONDS);
            legacyFuture.get(30, TimeUnit.SECONDS);
        }
        for (String id : GRAPH.keySet()) {
            assertSame(strictInitial.units().get(id), compiler.compileStrictAtto(GRAPH).units().get(id));
            assertSame(legacyInitial.units().get(id), compiler.compile(legacy).units().get(id));
        }
    }
}
