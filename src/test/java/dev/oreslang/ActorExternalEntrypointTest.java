package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ActorReceiverBinder;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Parser and static actor binder evidence, NOT guest runtime execution. */
final class ActorExternalEntrypointTest {
    private static final String ACTOR = "namespace foo; pub define actor Foo as f;\n";

    private static Ast.ExternalActorMethodDecl method(String source) {
        return assertInstanceOf(Ast.ExternalActorMethodDecl.class,
                Parser.parse(source).modules().getFirst().declarations().getFirst());
    }

    private static void rejects(String method, String reason) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ActorReceiverBinder.bind(Parser.parse(ACTOR + method)));
        assertTrue(ex.getMessage().contains(reason), ex.getMessage());
    }

    private static void rejectsHistorical(String source) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> Parser.parse(source));
        assertTrue(ex.getMessage().contains("E_HISTORICAL_FORM")
                && ex.getMessage().contains("mtd (Foo f) receive(ActorMail<T> mail)"), ex.getMessage());
    }

    /** atto-spec OSF-10 (open surface forms Q10): the `external mtd` marker is historical. */
    @Test void externalMarkerIsRejectedEverywhere() {
        rejectsHistorical("external mtd (Foo f) init(): void { return; }");
        rejectsHistorical("external mtd (Foo f) receive(ActorMail<int> mail): void { return; }");
        rejectsHistorical("define external mtd (Foo f) receive(ActorMail<int> mail): void { return; }");
        rejectsHistorical("pub external mtd (Foo f) ping(): void { return; }");
        rejectsHistorical("external mtd receive(Foo f)(ActorMail<int> mail): void { return; }");
        rejectsHistorical(ACTOR + "external mtd (Foo f) receive(ActorMail<int> mail): void { return; }");
        rejectsHistorical("define module m as\nexternal mtd (Foo f) receive(ActorMail<int> mail): void { return; }\nend");
        rejectsHistorical("define module m as\ndefine external mtd (Foo f) init(): void { return; }\nend");
    }

    @Test void plainReceiverFirstReceiveIsTheMailboxHandler() {
        var receive = method("mtd (Foo f) receive(ActorMail<int> mail): void { return; }");
        assertEquals("Foo", receive.actorName());
        assertEquals("receive", receive.name());
        assertFalse(receive.runtimeExternal());
        assertEquals(1, receive.parameters().size());
        assertEquals(Ast.Visibility.PRIVATE, receive.visibility());
        var defined = method("define mtd (Foo f) receive(ActorMail<int> mail): void { return; }");
        assertEquals(Ast.Visibility.PRIVATE, defined.visibility());
    }

    @Test void publicVisibilityIsOrdinary() {
        var normal = method("pub mtd (Foo f) bar(): void { return; }");
        assertEquals(Ast.Visibility.PUBLIC, normal.visibility());
        assertFalse(normal.runtimeExternal());
        assertFalse(method("define mtd bar(Foo f)(): void { return; }").runtimeExternal());
    }

    @Test void plainReceiveBindsAndAttachedInitHasNoSpelling() {
        String receive = "mtd (Foo f) receive(ActorMail<int> mail): void { return; }\n";
        assertEquals(1, ActorReceiverBinder.bind(Parser.parse(ACTOR + receive)).size());
        rejects("mtd (Foo f) init(): void { return; }", "external actor init is reserved");
        rejects("mtd (Foo f) init(int value): void { return; }", "external actor init is reserved");
    }

    @Test void binderChecksReceiveSignatureAndPrivacy() {
        rejects("pub mtd (Foo f) receive(ActorMail<int> mail): void { return; }",
                "external receive must be private");
        rejects("mtd (Foo f) receive(int x): void { return; }",
                "external receive must be private");
        rejects("mtd (Foo f) receive(ActorMail<int> mail): int { return 1; }",
                "external receive must be private");
    }

    @Test void duplicateReceiveWithDistinctPayloadIsStillDuplicate() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ActorReceiverBinder.bind(Parser.parse(ACTOR
                        + "mtd (Foo f) receive(ActorMail<int> x): void { return; }\n"
                        + "mtd (Foo f) receive(ActorMail<String> x): void { return; }")));
        assertTrue(ex.getMessage().contains("duplicate external actor method slot"),
                ex.getMessage());
    }

    @Test void forgedAstCannotBindAnAttachedInit() {
        var valid = method("mtd (Foo f) ping(): void { return; }");
        for (boolean marker : new boolean[] {false, true}) {
            var forged = new Ast.ExternalActorMethodDecl(
                    valid.actorName(), valid.receiverName(), "init",
                    valid.visibility(), valid.parameters(), valid.returnType(), valid.body(), marker);
            Ast.Program parsed = Parser.parse(ACTOR);
            Ast.ModuleDecl root = parsed.modules().getFirst();
            var adjusted = new Ast.ModuleDecl(root.name(), root.annotations(), root.contracts(),
                    java.util.List.of(root.declarations().getFirst(), forged));
            var program = new Ast.Program(parsed.namespace(), parsed.imports(),
                    java.util.List.of(adjusted));
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> ActorReceiverBinder.bind(program));
            assertTrue(ex.getMessage().contains("external actor init is reserved"),
                    ex.getMessage());
        }
    }

    @Test void syntaxAndNominalBindingAreNotExecutableActorIngress() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(
                        ACTOR + "mtd (Foo f) receive(ActorMail<int> mail): void { return; }")));
        assertTrue(ex.getMessage().contains("STANDALONE_ACTOR_LOWERING_UNSUPPORTED")
                        || ex.getMessage().contains("EXTERNAL_ACTOR_RECEIVER_LOWERING_UNSUPPORTED"),
                ex.getMessage());
    }

    @Test void crossFileNamespaceRetainsSourceProvenance() throws IOException {
        Path root = Path.of("contracts", "actor-external-entrypoints-v1");
        var sources = Map.of(
                "actor.atto", Parser.parse(Files.readString(root.resolve("actor.atto"))),
                "entrypoints.atto", Parser.parse(Files.readString(root.resolve("entrypoints.atto"))));
        var resolved = ActorReceiverBinder.bindSourceSet("test-package", sources);
        assertEquals(2, resolved.size());
        assertTrue(resolved.keySet().stream().anyMatch(k -> k.name().equals("receive")));
        assertTrue(resolved.keySet().stream().anyMatch(k -> k.name().equals("bar")));
        assertTrue(resolved.values().stream().noneMatch(v -> v.nominalBinding().method().runtimeExternal()));
    }
}
