package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.PackageLayout;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Independent cold compiler instances are the comparison oracle; no guest/AOT claim. */
final class IncrementalCleanGraphDifferentialTest {
    private static final String A = "src/a.atto", B = "src/b.atto", C = "src/c.atto",
            D = "src/d.atto", E = "src/e.atto";
    private static final Set<String> DIAMOND = Set.of(A,B,C,D);
    private static final PackageLayout ONE = new PackageLayout(Map.of("src","one"));
    private static final PackageLayout TWO = new PackageLayout(Map.of("src","two"));

    private static Map<String,String> graph(boolean body, boolean stringAbi, boolean extra) {
        String type = stringAbi ? "String" : "bool";
        String value = stringAbi ? (body ? "\"changed\"" : "\"base\"") : Boolean.toString(body);
        var units = new LinkedHashMap<String,String>();
        units.put(A, "pub fnc root(): " + type + " { return " + value + "; }");
        units.put(B, "import fnc {root} from \"./a.atto\"; pub fnc left(): " + type + " { return root(); }");
        units.put(C, "import fnc {root} from \"./a.atto\"; pub fnc right(): " + type + " { return root(); }");
        units.put(D, "import fnc {left} from \"./b.atto\"; import fnc {right} from \"./c.atto\"; "
                + "pub fnc join(): " + type + " { return left(); }");
        if (extra) units.put(E, "pub fnc independent(): bool { return true; }");
        return units;
    }

    private static IncrementalCompiler.BuildResult build(IncrementalCompiler c, boolean strict,
            Map<String,String> sources, PackageLayout layout) {
        return strict ? c.compileStrictAtto(sources, Map.of(), layout)
                : c.compile(sources, Map.of(), layout);
    }

    private static void compare(IncrementalCompiler.BuildResult warm, IncrementalCompiler.BuildResult cold) {
        assertEquals(cold.units().keySet(), warm.units().keySet());
        for (String id : cold.units().keySet()) {
            var expected = cold.units().get(id);
            var actual = warm.units().get(id);
            assertEquals(expected.unitId(), actual.unitId(), id);
            assertEquals(expected.packageId(), actual.packageId(), id);
            assertEquals(expected.namespace(), actual.namespace(), id);
            assertEquals(expected.sourceDigest(), actual.sourceDigest(), id);
            assertEquals(expected.abiDigest(), actual.abiDigest(), id);
            assertEquals(expected.dependencies(), actual.dependencies(), id);
            assertEquals(expected.sourceText(), actual.sourceText(), id);
            assertEquals(expected.program(), actual.program(), id);
        }
        assertEquals(cold.structuredNamespaceInterfaces(), warm.structuredNamespaceInterfaces());
        assertEquals(cold.packageInterfaces(), warm.packageInterfaces());
        assertEquals(cold.initializationGroups(), warm.initializationGroups());
    }

    @Test
    void mixedProfileDiamondEditsAgreeWithFreshCompilerAtEveryCommittedSnapshot() {
        var warm = new IncrementalCompiler();
        int comparisons = 0;
        for (boolean strict : new boolean[]{true,false}) {
            for (PackageLayout layout : new PackageLayout[]{ONE,TWO}) {
                var first = graph(false,false,true);
                var initial = build(warm,strict,first,layout);
                compare(initial,build(new IncrementalCompiler(),strict,first,layout)); comparisons++;

                var body = graph(true,false,true);
                var changed = build(warm,strict,body,layout);
                assertEquals(Set.of(A), changed.rebuiltUnits());
                assertEquals(Set.of(A), changed.reparsedUnits());
                assertEquals(Set.of(B,C,D,E), changed.reusedUnits());
                compare(changed,build(new IncrementalCompiler(),strict,body,layout)); comparisons++;

                var invalid = new LinkedHashMap<>(body);
                invalid.put(A,graph(true,true,true).get(A));
                var coldError = assertThrows(SourceUnitDiagnosticException.class,
                        () -> build(new IncrementalCompiler(),strict,invalid,layout));
                var warmError = assertThrows(SourceUnitDiagnosticException.class,
                        () -> build(warm,strict,invalid,layout));
                // Both branches must reject the same typed return mismatch.
                // Siblings B/C can be checked in either order; compare diagnostic
                // and require either of the two direct importers.
                assertTrue(Set.of(B,C).contains(coldError.unitId()),coldError::getMessage);
                assertTrue(Set.of(B,C).contains(warmError.unitId()),warmError::getMessage);
                assertTrue(coldError.detail().contains("return value has type STRING but expected BOOL"),
                        coldError::getMessage);
                assertTrue(warmError.detail().contains("return value has type STRING but expected BOOL"),
                        warmError::getMessage);
                var restored = build(warm,strict,body,layout);
                assertEquals(Set.of(A,B,C,D,E),restored.reusedUnits());
                for(String id : body.keySet()) assertSame(changed.units().get(id),restored.units().get(id));
                compare(restored,build(new IncrementalCompiler(),strict,body,layout)); comparisons++;

                var abi = graph(true,true,true);
                var typed = build(warm,strict,abi,layout);
                assertEquals(DIAMOND,typed.rebuiltUnits());
                assertEquals(Set.of(E),typed.reusedUnits());
                compare(typed,build(new IncrementalCompiler(),strict,abi,layout)); comparisons++;

                var removed = graph(true,true,false);
                var compact = build(warm,strict,removed,layout);
                assertEquals(DIAMOND,compact.reusedUnits());
                compare(compact,build(new IncrementalCompiler(),strict,removed,layout)); comparisons++;
                var readded = build(warm,strict,abi,layout);
                assertEquals(Set.of(E),readded.rebuiltUnits());
                assertEquals(DIAMOND,readded.reusedUnits());
                compare(readded,build(new IncrementalCompiler(),strict,abi,layout)); comparisons++;
                var unchanged = build(warm,strict,abi,layout);
                assertEquals(abi.keySet(),unchanged.reusedUnits());
                compare(unchanged,build(new IncrementalCompiler(),strict,abi,layout)); comparisons++;
            }
        }
        assertEquals(28,comparisons);
    }
}
