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
}
