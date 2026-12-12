package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.PackageLayout;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Ten-file acceptance slice: pinned namespace metadata and file-level invalidation. */
final class IncrementalPinnedNamespaceHistoryTest {
    private static final String A = "src/a0.atto";
    private static final String B = "src/a1.atto";
    private static final String X = "standalone/x.atto";
    private static final String Y = "standalone/y.atto";
    private static final String PKG1 = "p_" + "a".repeat(64);
    private static final String PKG2 = "p_" + "b".repeat(64);

    private static LinkedHashMap<String,String> inventory() {
        var input = new LinkedHashMap<String,String>();
        for (int i = 0; i < 8; i++) {
            String ns = i < 3 ? "alpha" : i < 6 ? "beta" : "gamma";
            input.put("src/a" + i + ".atto",
                    "namespace " + ns + "; pub fnc f" + i + "(): int { return " + i + "; }");
        }
        input.put(X, "pub fnc x(): int { return 10; }");
        input.put(Y, "pub fnc y(): int { return 11; }");
        return input;
    }

    private static PackageLayout layout(Map<String,String> input, String pkg) {
        var pins = new LinkedHashMap<String,String>();
        for (String id : input.keySet()) if (id.startsWith("src/")) pins.put(id, pkg);
        return PackageLayout.pinned(pins);
    }

    private static IncrementalCompiler.BuildResult build(IncrementalCompiler c,
            Map<String,String> input, PackageLayout layout, boolean strict) {
        return strict ? c.compileStrictAtto(input, Map.of(), layout)
                : c.compile(input, Map.of(), layout);
    }

    private static void equivalent(IncrementalCompiler.BuildResult actual,
            Map<String,String> input, PackageLayout layout, boolean strict) {
        var clean = build(new IncrementalCompiler(), input, layout, strict);
        assertEquals(clean.units().keySet(), actual.units().keySet());
        assertEquals(clean.structuredNamespaceInterfaces(), actual.structuredNamespaceInterfaces());
        assertEquals(clean.packageInterfaces(), actual.packageInterfaces());
        for (String id : input.keySet()) {
            var a = actual.units().get(id); var b = clean.units().get(id);
            assertEquals(b.packageId(), a.packageId(), id);
            assertEquals(b.namespace(), a.namespace(), id);
            assertEquals(b.sourceDigest(), a.sourceDigest(), id);
            assertEquals(b.abiDigest(), a.abiDigest(), id);
            assertEquals(b.dependencies(), a.dependencies(), id);
        }
        // Independent units have no dependency edges; compare barrier membership,
        // not arbitrary ordering between independent SCCs.
        assertEquals(new HashSet<>(clean.initializationGroups()),
                new HashSet<>(actual.initializationGroups()));
    }

    private static void delta(IncrementalCompiler.BuildResult before,
            IncrementalCompiler.BuildResult after, Set<String> changed) {
        assertEquals(changed, after.rebuiltUnits());
        assertEquals(changed, after.reparsedUnits());
        var reused = new HashSet<>(after.units().keySet());
        reused.removeAll(changed);
        assertEquals(reused, after.reusedUnits());
        for (String id : reused) assertSame(before.units().get(id), after.units().get(id), id);
    }

    private static void history(boolean strict) {
        var c = new IncrementalCompiler();
        var source = inventory();
        var p1 = layout(source, PKG1);
        var cold = build(c, source, p1, strict);
        assertEquals(10, cold.rebuiltUnits().size());
        assertEquals(5, cold.structuredNamespaceInterfaces().size());
        assertEquals("pkg:" + PKG1, cold.units().get(A).packageId());
        assertEquals("alpha", cold.units().get(B).namespace());
        assertEquals("file:" + X, cold.units().get(X).packageId());
        assertEquals("file:" + Y, cold.units().get(Y).packageId());
        assertNull(cold.units().get(X).namespace());
        assertNull(cold.units().get(Y).namespace());
        equivalent(cold, source, p1, strict);
        var warm = build(c, source, p1, strict);
        delta(cold, warm, Set.of());

        source.put(X, "pub fnc x(): int { return 12; }");
        var standalone = build(c, source, p1, strict);
        delta(warm, standalone, Set.of(X));
        assertEquals(warm.structuredNamespaceInterfaces(), standalone.structuredNamespaceInterfaces());
        equivalent(standalone, source, p1, strict);

        source.put(A, source.get(A).replace("return 0", "return 99"));
        var body = build(c, source, p1, strict);
        delta(standalone, body, Set.of(A));
        assertEquals(standalone.structuredNamespaceInterfaces(), body.structuredNamespaceInterfaces());
        equivalent(body, source, p1, strict);

        source.put(A, "namespace alpha; pub fnc f0(int n): int { return n; }");
        var abi = build(c, source, p1, strict);
        delta(body, abi, Set.of(A));
        assertNotEquals(body.structuredNamespaceInterfaces(), abi.structuredNamespaceInterfaces());
        equivalent(abi, source, p1, strict);

        source.put(A, source.get(A).replace("namespace alpha", "namespace gamma"));
        var moved = build(c, source, p1, strict);
        delta(abi, moved, Set.of(A));
        assertEquals("gamma", moved.units().get(A).namespace());
        assertEquals(5, moved.structuredNamespaceInterfaces().size());
        equivalent(moved, source, p1, strict);

        String removed = source.remove(X);
        var reduced = build(c, source, p1, strict);
        delta(moved, reduced, Set.of());
        assertFalse(reduced.units().containsKey(X));
        assertEquals(4, reduced.structuredNamespaceInterfaces().size());
        equivalent(reduced, source, p1, strict);
        source.put(X, removed);
        var restored = build(c, source, p1, strict);
        delta(reduced, restored, Set.of(X));
        assertNotSame(moved.units().get(X), restored.units().get(X));
        equivalent(restored, source, p1, strict);

        var p2 = layout(source, PKG2);
        var switched = build(c, source, p2, strict);
        // Current compiler deliberately invalidates the whole profile on layout change.
        assertEquals(source.keySet(), switched.rebuiltUnits());
        assertEquals(source.keySet(), switched.reparsedUnits());
        assertEquals("pkg:" + PKG2, switched.units().get(A).packageId());
        assertEquals("pkg:" + PKG1, restored.units().get(A).packageId());
        equivalent(switched, source, p2, strict);
        delta(switched, build(c, source, p2, strict), Set.of());
        System.out.println("PINNED_NAMESPACE_HISTORY_PASS profile=" + (strict ? "strict" : "legacy")
                + " files=10 namespaceGroups=3 standalone=2 comparisons=8");
    }

    @Test void strictPinnedNamespaceHistory() { history(true); }
    @Test void legacyPinnedNamespaceHistory() { history(false); }
}
