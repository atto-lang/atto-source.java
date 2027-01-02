package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.nodes.AttoActorStateManifestV1;
import dev.oreslang.nodes.OresEvalRootNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/** Compile-time actor upgrade check (atto-cbc21 HU02, HU03) against the check a live upgrade runs. */
final class AttoActorStateManifestV1Test {
    private static final String V1 = counter("int", "let int count = 0;");

    /** A field without an initializer is one that {@code init} sets. */
    private static String counter(String message, String fields) {
        String sets = java.util.regex.Pattern.compile("let (int|bool) (\\w+);").matcher(fields).results()
                .map(field -> "set s." + field.group(2) + " <- " + (field.group(1).equals("int") ? "1" : "true") + "; ")
                .collect(java.util.stream.Collectors.joining());
        return """
                define actor Counter as
                  state { %s }
                  %s
                  receive(ActorMail<%s> mail): void { return; }
                end
                pub routine main(): void { return; }
                """.formatted(fields, sets.isEmpty() ? "" : "init(): void using state.write { self.handle_state(critical-write |s| -> { " + sets + "}); }", message);
    }

    private static Map<String, ActorRuntime.SourceUpgradeIdentity> identities(String source) {
        return OresEvalRootNode.actorUpgradeIdentities(
                OresCompiler.parseAndTypeCheck(source), "counter.atto", false);
    }

    private static List<String> refusals(String from, String to) {
        return AttoActorStateManifestV1.refusals(
                AttoActorStateManifestV1.parse(AttoActorStateManifestV1.render(identities(from))),
                identities(to));
    }

    @Test
    void theVerdictEqualsTheLiveUpgradeCheckOnEveryPair() {
        List<String> choicesA = new ArrayList<>(List.of("")), choicesB = new ArrayList<>(List.of(""));
        for (String field : List.of("int %s;", "int %s = 1;", "bool %s;", "bool %s = true;",
                "String %s = \"x\";")) {
            choicesA.add("let " + field.formatted("a"));
            choicesB.add("let " + field.formatted("b"));
        }
        choicesA.add("val int a = 1;");
        List<Map<String, ActorRuntime.SourceUpgradeIdentity>> versions = new ArrayList<>();
        for (String a : choicesA) {
            for (String b : choicesB) {
                if (!(a + b).isEmpty()) versions.add(identities(counter("int", a + "\n  " + b)));
            }
        }
        versions.add(identities(counter("String", "let int a = 1;")));
        int admitted = 0, refused = 0;
        for (var from : versions) {
            for (var to : versions) {
                String live = from.get("Counter").incompatibilityWith(to.get("Counter"));
                List<String> compileTime = AttoActorStateManifestV1.refusals(
                        AttoActorStateManifestV1.parse(AttoActorStateManifestV1.render(from)), to);
                assertEquals(live == null, compileTime.isEmpty(), () -> live + " vs " + compileTime);
                if (live == null) admitted++; else refused++;
            }
        }
        assertEquals(42, versions.size());
        assertTrue(admitted > versions.size() && refused > 0, admitted + " admitted, " + refused + " refused");
    }

    @Test
    void identitiesEqualTheLinkedExecutors() {
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, V1, "counter.atto").buildLiteral());
            context.enter();
            try {
                assertEquals(OresContext.get(null).sourceActorExecutor("counter.atto").upgradeIdentity("Counter"),
                        identities(V1).get("Counter"));
            } finally {
                context.leave();
            }
        }
    }

    @Test
    void refusalsNameTheField() {
        assertEquals(List.of(
                "E_UPGRADE_FIELD_UNSOURCED: actor Counter: new field 'sum' has no literal initializer to start from",
                "E_UPGRADE_MIGRATE_MISSING: actor Counter: field 'count' was removed or renamed, which needs an explicit migrator"),
                refusals(counter("int", "let int count = 0; let bool known;"), counter("int", "let int sum; let bool known;")));
        assertEquals(List.of("E_UPGRADE_MIGRATE_MISSING: actor Counter: field 'count' changed type from int to bool, "
                + "which needs an explicit migrator"), refusals(V1, counter("int", "let bool count = true;")));
        assertEquals(List.of(), refusals(V1, counter("String", "let int count = 0;")));
        String unknown = counter("Object", "let int count = 0;");
        assertEquals(List.of("E_UPGRADE_SEAM_INCOMPATIBLE: actor Counter: message protocol changed, and cannot be compared"),
                refusals(V1, unknown));
        assertEquals(List.of("E_UPGRADE_SEAM_INCOMPATIBLE: actor Counter: message protocol changed, and cannot be compared"),
                AttoActorStateManifestV1.refusals(AttoActorStateManifestV1.parse(withoutMessages(V1)),
                        identities(counter("String", "let int count = 0;"))));
        assertEquals(List.of(), AttoActorStateManifestV1.refusals(
                AttoActorStateManifestV1.parse(withoutMessages(V1)), identities(V1)));
        assertEquals(List.of("E_UPGRADE_ACTOR_REMOVED: actor Counter: not defined by this version"),
                refusals(V1, V1.replace("Counter", "Gauge")));
    }

    /** The manifest that earlier compilers wrote. */
    private static String withoutMessages(String source) {
        return AttoActorStateManifestV1.render(identities(source)).replace("java.v2", "java.v1").replaceAll("messages .*\n", "");
    }

    /** Both ways to write an initializer name the same field, and refusals use that name. */
    @Test
    void sealedStateUsesTheSourceFieldNames() {
        String sealed = counter("int", "let int count: 0");
        assertEquals(identities(V1).get("Counter").stateDescriptor(), identities(sealed).get("Counter").stateDescriptor());
        assertEquals(List.of(), refusals(V1, sealed));
        assertEquals(List.of(), refusals(sealed, counter("int", "let int count: 0 let int seen: 0")));
        assertEquals(List.of(
                "E_UPGRADE_MIGRATE_MISSING: actor Counter: field 'count' was removed or renamed, which needs an explicit migrator"),
                refusals(sealed, counter("int", "let int sum: 0")));
    }

    @Test
    void aTornOrEditedManifestIsRejected() {
        String text = AttoActorStateManifestV1.render(identities(V1));
        assertEquals(1, AttoActorStateManifestV1.parse(text).size());
        List<String> bad = new ArrayList<>();
        for (int n = 0; n < text.length(); n++) bad.add(text.substring(0, n));
        bad.add(text + "x");
        bad.add(text.replace("java.v2", "java.v3"));
        bad.add(text.replace("java.v2", "java.v1"));
        bad.add(text.replace("on_message(int)", "on_message(String)"));
        bad.add(text.replace("count:int", "sum:int"));
        bad.add(text.replace("actor Counter", "actor Gauge"));
        bad.add(text.replace("end\n", text.substring(text.indexOf("actor "))));
        for (String manifest : bad) {
            var error = assertThrows(IllegalArgumentException.class, () -> AttoActorStateManifestV1.parse(manifest));
            assertTrue(error.getMessage().startsWith("E_UPGRADE_MANIFEST_INVALID"), error.getMessage());
        }
    }
}
