package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ActorReceiverBinder;
import org.junit.jupiter.api.Test;
import java.util.LinkedHashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

final class NamespaceReceiverOwnershipTest {
    private static Ast.Program unit(String namespace, String body) {
        return Parser.parse("use namespace " + namespace + ";\n" + body);
    }
    private static final String ACTOR = "pub define actor Worker as worker;";
    private static final String METHOD = "define pub mtd (Worker w) ping(): void { return; }";
    private static final String PACKAGE = "test@1";
    private static Map<ActorReceiverBinder.SourceSlot, ActorReceiverBinder.SourceBinding>
    bind(Map<String, Ast.Program> units) {
        return ActorReceiverBinder.bindSourceSet(PACKAGE, units);
    }
    private static String rejection(Map<String, Ast.Program> units) {
        return assertThrows(IllegalArgumentException.class, () -> bind(units)).getMessage();
    }
    @Test void foreignActorRejected() {
        String error = rejection(Map.of("a.atto", unit("foo", ACTOR),
                "b.atto", unit("bar", METHOD)));
        assertTrue(error.contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error);
        assertTrue(error.contains("[foo]"), error);
    }
    @Test void localActorWinsOverForeignHomonym() {
        var bound = bind(Map.of("a.atto", unit("foo", ACTOR),
                "b.atto", unit("bar", ACTOR), "c.atto", unit("bar", METHOD)));
        assertEquals(1, bound.size());
        var binding = bound.get(new ActorReceiverBinder.SourceSlot(PACKAGE, "bar", "Worker", "ping", 0));
        assertNotNull(binding);
        assertEquals("b.atto", binding.actorUnit());
        assertEquals("c.atto", binding.methodUnit());
    }
    @Test void foreignClassRejected() {
        String error = rejection(Map.of("a.atto", unit("foo", "define class Worker as end"),
                "b.atto", unit("bar", METHOD)));
        assertTrue(error.contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error);
    }
    @Test void localClassCannotAcquireForeignActorAuthority() {
        String error = rejection(Map.of("a.atto", unit("foo", ACTOR),
                "b.atto", unit("bar", "define class Worker as end"),
                "c.atto", unit("bar", METHOD)));
        assertTrue(error.contains("has no nominal actor"), error);
        assertFalse(error.contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error);
    }
    @Test void absentReceiverRetainsUnknownDiagnostic() {
        String error = rejection(Map.of("a.atto", unit("bar", METHOD)));
        assertTrue(error.contains("has no nominal actor"), error);
        assertFalse(error.contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error);
    }
    @Test void distinctPackageIdentitiesRemainDistinct() {
        var units = Map.of("a.atto", unit("bar", ACTOR), "b.atto", unit("bar", METHOD));
        var a = bind(units);
        var b = ActorReceiverBinder.bindSourceSet("other@1", units);
        assertEquals(1, a.size());
        assertEquals(1, b.size());
        assertTrue(java.util.Collections.disjoint(a.keySet(), b.keySet()));
    }
    @Test void foreignDiagnosticIsOrderIndependent() {
        var units = new LinkedHashMap<String, Ast.Program>();
        units.put("z.atto", unit("zeta", ACTOR));
        units.put("a.atto", unit("alpha", ACTOR));
        units.put("m.atto", unit("bar", METHOD));
        String error = rejection(units);
        assertTrue(error.contains("[alpha, zeta]"), error);
    }

    /** Independent three-kind projection of the finite model onto real parsed source sets.
     * A successful binder result is static metadata, not runtime method authority. */
    @Test void finiteModelAgreesWithRealParserAndBinder() {
        String[] namespaces = {"alpha", "beta"};
        String[] types = {"Worker", "Other"};
        String[] aliases = {"worker", "other"};
        int checks = 0;
        for (int encoded = 0; encoded < 81; encoded++) {
            int remaining = encoded;
            int[][] kind = new int[2][2];
            for (int n = 0; n < 2; n++) for (int t = 0; t < 2; t++) {
                kind[n][t] = remaining % 3;
                remaining /= 3;
            }
            for (int qn = 0; qn < 2; qn++) for (int qt = 0; qt < 2; qt++) {
                // Parse actual Atto declarations, rather than synthesizing binder outputs.
                Map<String, Ast.Program> units = new LinkedHashMap<>();
                for (int n = 0; n < 2; n++) for (int t = 0; t < 2; t++) {
                    String declaration = switch (kind[n][t]) {
                        case 0 -> null;
                        case 1 -> "pub define actor " + types[t] + " as " + aliases[t] + ";";
                        case 2 -> "define class " + types[t] + " as end";
                        default -> throw new AssertionError("bad kind");
                    };
                    if (declaration != null) {
                        units.put("decl" + n + t + ".atto", unit(namespaces[n], declaration));
                    }
                }
                units.put("method.atto", unit(namespaces[qn],
                        "define pub mtd (" + types[qt] + " w) ping(): void { return; }"));
                int local = kind[qn][qt];
                boolean foreignOnly = local == 0 && kind[1-qn][qt] != 0;
                String context = "case=" + encoded + " namespace=" + qn + " type=" + qt;
                for (String pkg : new String[]{"test@1", "other@1"}) {
                    if (local == 1) {
                        var actual = ActorReceiverBinder.bindSourceSet(pkg, units);
                        assertEquals(1, actual.size(), context);
                        var slot = new ActorReceiverBinder.SourceSlot(
                                pkg, namespaces[qn], types[qt], "ping", 0);
                        var binding = actual.get(slot);
                        assertNotNull(binding, context);
                        assertEquals("decl" + qn + qt + ".atto", binding.actorUnit(), context);
                        assertEquals("method.atto", binding.methodUnit(), context);
                    } else {
                        var error = assertThrows(IllegalArgumentException.class,
                                () -> ActorReceiverBinder.bindSourceSet(pkg, units), context);
                        assertEquals(foreignOnly,
                                error.getMessage().contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"),
                                context + ": " + error.getMessage());
                        if (!foreignOnly) assertTrue(
                                error.getMessage().contains("has no nominal actor"), context);
                    }
                    checks++;
                }
            }
        }
        assertEquals(648, checks);
    }

    @Test void separatePackageCannotSupplyReceiverAuthority() {
        var owner = Map.of("owner.atto", unit("bar", ACTOR));
        var caller = Map.of("method.atto", unit("bar", METHOD));
        assertTrue(ActorReceiverBinder.bindSourceSet("owner@1", owner).isEmpty());
        var error = assertThrows(IllegalArgumentException.class,
                () -> ActorReceiverBinder.bindSourceSet("caller@1", caller));
        assertTrue(error.getMessage().contains("has no nominal actor"), error.getMessage());
    }

    @Test void canonicalSelfReceiverBindsOnlyLocalActor() {
        var bound = bind(Map.of("a.atto", unit("bar", ACTOR),
                "b.atto", unit("bar", "pub mtd (Worker self) ping(): void { return; }")));
        assertEquals(1, bound.size());
        assertEquals("self", bound.values().iterator().next().nominalBinding().method().receiverName());
    }
    @Test void legacyNameFirstSelfCannotAttachAcrossNamespaces() {
        String error = rejection(Map.of("a.atto", unit("foo", ACTOR),
                "b.atto", unit("bar", "define mtd ping(Worker self)(): void { return; }")));
        assertTrue(error.contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error);
    }
    @Test void repeatedNamespaceHeaderRejected() {
        for (String header : java.util.List.of("use namespace bar;", "namespace bar;",
                "use default namespace(1);")) {
            var error = assertThrows(IllegalArgumentException.class, () ->
                    Parser.parse("use namespace foo;\n" + ACTOR + "\n" + header));
            assertTrue(error.getMessage().contains("namespace header must occur once"), error.getMessage());
        }
    }

    @Test void unresolvedDerivedNamespaceCannotGrantReceiverOwnership() {
        var units = Map.of("src/foo/actor.atto", Parser.parse("use default namespace(1); " + ACTOR),
                "src/bar/method.atto", Parser.parse("use default namespace(1); " + METHOD));
        String error = rejection(units);
        assertTrue(error.contains("UNRESOLVED_RECEIVER_NAMESPACE"), error);
    }

    @Test void resolvedDerivedNamespaceBindsOnlyWithinItsFolder() {
        var layout = new dev.oreslang.compiler.PackageLayout(Map.of("src", "pkg"));
        String actorId = "src/foo/actor.atto";
        String methodId = "src/foo/method.atto";
        var actor = layout.withEffectiveNamespace(actorId, Parser.parse("use default namespace(1); " + ACTOR));
        var method = layout.withEffectiveNamespace(methodId, Parser.parse("use default namespace(1); " + METHOD));
        var bound = ActorReceiverBinder.bindSourceSet(layout.packageId(actorId), Map.of(actorId, actor, methodId, method));
        assertEquals(1, bound.size());
        assertEquals("foo", bound.keySet().iterator().next().namespace());
        String foreign = "src/bar/method.atto";
        var foreignMethod = layout.withEffectiveNamespace(foreign, Parser.parse("use default namespace(1); " + METHOD));
        String error = rejection(Map.of(actorId, actor, foreign, foreignMethod));
        assertTrue(error.contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error);
    }

    @Test void incrementalPackageRejectsForeignReceiverBeforePerUnitLowering() {
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        var layout = new dev.oreslang.compiler.PackageLayout(Map.of("src", "pkg"));
        var error = assertThrows(IllegalArgumentException.class, () -> compiler.compile(Map.of(
                "src/foo/actor.atto", "use default namespace(1); pub define actor Worker as end",
                "src/bar/method.atto", "use default namespace(1); " + METHOD), Map.of(), layout));
        assertTrue(error.getMessage().contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error.getMessage());
    }

    @Test void pinnedPackageIdsCannotLendForeignReceiverAuthority() {
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        var layout = dev.oreslang.compiler.PackageLayout.pinned(Map.of(
                "one/actor.atto", "p_" + "a".repeat(64),
                "two/method.atto", "p_" + "b".repeat(64)));
        var error = assertThrows(IllegalArgumentException.class, () -> compiler.compile(Map.of(
                "one/actor.atto", "use namespace same; pub define actor Worker as end",
                "two/method.atto", "use namespace same; " + METHOD), Map.of(), layout));
        assertTrue(error.getMessage().contains("has no nominal actor"), error.getMessage());
        assertFalse(error.getMessage().contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error.getMessage());
    }

    @Test void removingOwnerFromSnapshotRevokesStaticBinding() {
        var units = new LinkedHashMap<String, Ast.Program>();
        units.put("owner.atto", unit("bar", ACTOR));
        units.put("method.atto", unit("bar", METHOD));
        assertEquals(1, bind(units).size());
        units.remove("owner.atto");
        String error = rejection(units);
        assertTrue(error.contains("has no nominal actor"), error);
    }

    @Test void validPackageMetadataDoesNotEnableExecutableExternalMethod() {
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        var layout = new dev.oreslang.compiler.PackageLayout(Map.of("src", "pkg"));
        var error = assertThrows(IllegalArgumentException.class, () -> compiler.compile(Map.of(
                "src/bar/actor.atto", "use namespace bar; pub define actor Worker as end " + METHOD),
                Map.of(), layout));
        assertTrue(error.getMessage().contains("EXTERNAL_ACTOR_RECEIVER_LOWERING_UNSUPPORTED"), error.getMessage());
    }

    @Test void physicalPinnedUnitsUseExactPackageIdentityNotPathSpelling() {
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        String owner = "/workspace/provider/foo/actor.atto";
        String caller = "/workspace/provider/bar/method.atto";
        String pkg = "p_" + "a".repeat(64);
        var layout = dev.oreslang.compiler.PackageLayout.pinned(Map.of(owner, pkg, caller, pkg));
        var error = assertThrows(IllegalArgumentException.class, () -> compiler.compile(Map.of(
                owner, "use namespace foo; pub define actor Worker as end",
                caller, "use namespace bar; " + METHOD), Map.of(), layout));
        assertTrue(error.getMessage().contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"), error.getMessage());
    }

    @Test void physicalAndLogicalPinnedIdsCannotAlias() {
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        String physical = "/workspace/foo/actor.atto";
        String logical = "workspace/foo/actor.atto";
        String method = "/workspace/foo/method.atto";
        String pkg = "p_" + "a".repeat(64);
        var layout = dev.oreslang.compiler.PackageLayout.pinned(Map.of(physical, pkg, logical, pkg, method, pkg));
        var error = assertThrows(IllegalArgumentException.class, () -> compiler.compile(Map.of(
                physical, "use namespace foo; pub define actor Worker as end",
                logical, "use namespace foo; define class Worker as end",
                method, "use namespace foo; " + METHOD), Map.of(), layout));
        assertTrue(error.getMessage().contains("duplicate") || error.getMessage().contains("collision")
                || error.getMessage().contains("ambiguous"), error.getMessage());
        assertFalse(error.getMessage().contains("invalid package-relative source unit ID"), error.getMessage());
    }

    @Test void receiverPreflightRejectionsPreserveCommittedCacheAndMatchCleanBuild() {
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        var layout = new dev.oreslang.compiler.PackageLayout(Map.of("src", "pkg"));
        String stable = "src/stable.atto";
        var committed = Map.of(stable, "pub fnc answer(): int { return 42; }");
        var first = compiler.compile(committed, Map.of(), layout);
        var bad = new LinkedHashMap<String, String>();
        bad.put(stable, "pub fnc answer(): int { return 99; }");
        bad.put("src/foo/actor.atto", "use namespace foo; pub define actor Worker as end");
        bad.put("src/bar/method.atto", "use namespace bar; " + METHOD);
        for (int edit = 0; edit < 2; edit++) {
            String expected = edit == 0 ? "EXTERNAL_RECEIVER_NAMESPACE_MISMATCH" : "has no nominal actor";
            if (edit == 1) bad.remove("src/foo/actor.atto");
            var cleanError = assertThrows(IllegalArgumentException.class,
                    () -> new dev.oreslang.compiler.IncrementalCompiler().compile(bad, Map.of(), layout));
            var warmError = assertThrows(IllegalArgumentException.class,
                    () -> compiler.compile(bad, Map.of(), layout));
            assertTrue(warmError.getMessage().contains(expected), warmError.getMessage());
            assertEquals(cleanError.getMessage(), warmError.getMessage());
            var recovered = compiler.compile(committed, Map.of(), layout);
            assertTrue(recovered.reparsedUnits().isEmpty());
            assertTrue(recovered.rebuiltUnits().isEmpty());
            assertSame(first.units().get(stable), recovered.units().get(stable));
        }
    }

    @Test void omittedPinnedNamespaceNeverObtainsReceiverAuthority() {
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        String owner = "/workspace/actor.atto";
        String method = "/workspace/method.atto";
        String pkg = "p_" + "a".repeat(64);
        var layout = dev.oreslang.compiler.PackageLayout.pinned(Map.of(owner, pkg, method, pkg));
        var error = assertThrows(IllegalArgumentException.class, () -> compiler.compile(Map.of(
                owner, "use namespace foo; pub define actor Worker as end",
                method, METHOD), Map.of(), layout));
        assertTrue(error.getMessage().contains("UNRESOLVED_RECEIVER_NAMESPACE"), error.getMessage());
    }
}
