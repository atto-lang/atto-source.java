package dev.oreslang.runtime;

import dev.oreslang.runtime.AttoActorStateMigratorV1.Carry;
import dev.oreslang.runtime.AttoActorStateMigratorV1.Descriptor;
import dev.oreslang.runtime.AttoActorStateMigratorV1.Drop;
import dev.oreslang.runtime.AttoActorStateMigratorV1.Initialize;
import dev.oreslang.runtime.AttoActorStateMigratorV1.NeedsHandler;
import dev.oreslang.runtime.AttoActorStateMigratorV1.Result;
import dev.oreslang.runtime.AttoActorStateMigratorV1.Status;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AttoActorStateMigratorV1Test {

    /** atto-source.llvm #2145 tests/fixtures/atto-hot-deploy/counter-v1.atto and -v4-schema.atto. */
    static final String COUNTER_V1 = "atto.actor.state.v1|Counter|0:total:int:mut|";
    static final String COUNTER_V4 = "atto.actor.state.v1|Counter|0:total:int:mut|1:seen:int:mut|";

    static LinkedHashMap<String, Object> values(Object... kv) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void statusCodesMatchTheNativeHeap() {
        int[] expected = {0, 1, 2, 3, 4, 5, 6};
        Status[] all = Status.values();
        assertEquals(expected.length, all.length);
        for (int i = 0; i < all.length; i++) assertEquals(expected[i], all[i].code);
    }

    @Test
    void descriptorParsesOnlyCanonicalBytes() {
        Descriptor d = Descriptor.parse(COUNTER_V4);
        assertEquals("Counter", d.actorType());
        assertEquals(2, d.fields().size());
        assertEquals(COUNTER_V4, d.canonical());
        assertEquals("atto.actor.state.v1|Empty|", Descriptor.parse("atto.actor.state.v1|Empty|").canonical());
        for (String bad : List.of(
                "atto.actor.state.v1|Counter|0:total:int:mut",          // no trailing bar
                "atto.actor.state.v1|Counter|1:total:int:mut|",         // index gap
                "atto.actor.state.v1|Counter|0:total:int:var|",         // bad mutability
                "atto.actor.state.v1|Counter|0:a:int:mut|1:a:int:let|", // duplicate name
                "atto.actor.state.v2|Counter|")) {
            assertThrows(IllegalArgumentException.class, () -> Descriptor.parse(bad), bad);
        }
    }

    @Test
    void sameSchemaCarriesEverything() {
        Result r = AttoActorStateMigratorV1.migrate(COUNTER_V1, COUNTER_V1, values("total", 41L), Set.of(), Set.of());
        assertEquals(Status.OK, r.status());
        assertEquals(Map.of("total", 41L), r.carried());
        assertTrue(r.plan().rollbackAutomatic());
    }

    @Test
    void addedFieldWithInitializerIsInitializedByTheCandidate() {
        Result r = AttoActorStateMigratorV1.migrate(COUNTER_V1, COUNTER_V4, values("total", 41L), Set.of("seen"), Set.of());
        assertEquals(Status.OK, r.status(), r.detail());
        assertEquals(List.of(new Carry("total"), new Initialize("seen")), r.plan().steps());
        assertEquals(Map.of("total", 41L), r.carried());
        assertEquals(List.of("seen"), r.initialize());
        assertTrue(r.plan().rollbackAutomatic(), "v1 can still read v4's total; seen is extra");
    }

    @Test
    void addedFieldWithoutInitializerIsRefused() {
        Result r = AttoActorStateMigratorV1.migrate(COUNTER_V1, COUNTER_V4, values("total", 41L), Set.of(), Set.of());
        assertEquals(Status.SHAPE, r.status());
        assertTrue(r.carried().isEmpty() && r.initialize().isEmpty());
    }

    @Test
    void removedFieldNeedsExplicitDropAndBlocksAutomaticRollback() {
        LinkedHashMap<String, Object> old = values("total", 41L, "seen", 3L);
        Result refused = AttoActorStateMigratorV1.migrate(COUNTER_V4, COUNTER_V1, old, Set.of(), Set.of());
        assertEquals(Status.SHAPE, refused.status());
        Result ok = AttoActorStateMigratorV1.migrate(COUNTER_V4, COUNTER_V1, old, Set.of(), Set.of("seen"));
        assertEquals(Status.OK, ok.status(), ok.detail());
        assertEquals(List.of(new Carry("total"), new Drop("seen")), ok.plan().steps());
        assertFalse(ok.plan().rollbackAutomatic(), "a drop discards acknowledged state");
        assertEquals(values("total", 41L, "seen", 3L), old, "old snapshot untouched");
    }

    @Test
    void explicitDropMustNameARemovedField() {
        Result r = AttoActorStateMigratorV1.migrate(COUNTER_V1, COUNTER_V4, values("total", 41L),
                Set.of("seen"), Set.of("total"));
        assertEquals(Status.SHAPE, r.status());
    }

    @Test
    void retypedFieldNeedsAHandler() {
        String v2 = "atto.actor.state.v1|Counter|0:total:String:mut|";
        Result r = AttoActorStateMigratorV1.migrate(COUNTER_V1, v2, values("total", 41L), Set.of(), Set.of());
        assertEquals(Status.SHAPE, r.status());
        assertEquals(List.of(new NeedsHandler("total", "int", "String")), r.plan().steps());
        assertFalse(r.plan().automatic());
    }

    @Test
    void mutabilityFlipIsACarry() {
        String let = "atto.actor.state.v1|Counter|0:total:int:let|";
        Result r = AttoActorStateMigratorV1.migrate(COUNTER_V1, let, values("total", 41L), Set.of(), Set.of());
        assertEquals(Status.OK, r.status());
        assertEquals(List.of(new Carry("total")), r.plan().steps());
        assertTrue(r.plan().rollbackAutomatic(), "matches atto-borrow-checker.rs #107");
    }

    @Test
    void renameIsNeverInferredFromNames() {
        String renamed = "atto.actor.state.v1|Counter|0:sum:int:mut|";
        Result r = AttoActorStateMigratorV1.migrate(COUNTER_V1, renamed, values("total", 41L),
                Set.of("sum"), Set.of("total"));
        assertEquals(List.of(new Initialize("sum"), new Drop("total")), r.plan().steps());
        assertEquals(Status.OK, r.status(), "explicit initialize + drop, value not carried");
        assertTrue(r.carried().isEmpty());
    }

    @Test
    void actorTypeChangeIsAnIdentityRefusal() {
        String other = "atto.actor.state.v1|Ledger|0:total:int:mut|";
        assertEquals(Status.IDENTITY, AttoActorStateMigratorV1.migrate(COUNTER_V1, other,
                values("total", 41L), Set.of(), Set.of()).status());
    }

    @Test
    void snapshotMustMatchTheOldDescriptor() {
        for (LinkedHashMap<String, Object> bad : List.of(
                values("total", 41),             // Integer, not Long
                values("total", 41L, "x", 1L),   // extra field
                values(),                        // missing field
                values("sum", 41L))) {           // wrong name
            assertEquals(Status.SHAPE, AttoActorStateMigratorV1.migrate(COUNTER_V1, COUNTER_V4, bad,
                    Set.of("seen"), Set.of()).status(), bad.toString());
        }
        String mixed = "atto.actor.state.v1|Mixed|0:n:int:mut|1:on:bool:let|2:tag:String:mut|";
        Result r = AttoActorStateMigratorV1.migrate(mixed, mixed, values("n", 1L, "on", true, "tag", "a"),
                Set.of(), Set.of());
        assertEquals(Status.OK, r.status());
        assertEquals(List.of("n", "on", "tag"), List.copyOf(r.carried().keySet()));
    }

    @Test
    void malformedDescriptorIsAShapeRefusal() {
        assertEquals(Status.SHAPE, AttoActorStateMigratorV1.migrate("garbage", COUNTER_V1,
                values("total", 1L), Set.of(), Set.of()).status());
    }
}
