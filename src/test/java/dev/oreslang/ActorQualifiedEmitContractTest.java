package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.AnnotationExpander;
import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class ActorQualifiedEmitContractTest {
    private static final String PROVIDER = """
            define module messages as
              pub define class Input as pub val int value; end
              pub define class Output as pub val int value; end
            end
            """;

    private static final String IMPORT = "import module messages as payload from \"./provider.atto\";\n";

    private static String actor(String header, String method) {
        return IMPORT + "define serial actor Transform " + header + " as\n"
                + method + "\nend\n";
    }

    private static String receive(String body) {
        return "susp receive(ActorMail<int> mail): void { " + body + " }";
    }

    private static Ast.ClassDecl actorClass(Ast.Program program) {
        return program.modules().stream().flatMap(module -> module.declarations().stream())
                .filter(Ast.ClassDecl.class::isInstance).map(Ast.ClassDecl.class::cast)
                .findFirst().orElseThrow();
    }

    private static void check(String source) {
        new IncrementalCompiler().compile(Map.of("provider.atto", PROVIDER,
                "entry.atto", source));
    }

    private static void reject(String source, String diagnostic) {
        var failure = assertThrows(IllegalArgumentException.class, () -> check(source));
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test void qualifiedHeaderPreservesThreeDistinctContracts() {
        String source = actor("receives payload.Input emits payload.Output sends bool",
                receive("return;"));
        var parsed = actorClass(Parser.parse(source)).actorMessageContract();
        assertEquals("payload.Input", parsed.receives().name());
        assertEquals("payload.Output", parsed.emits().name());
        assertEquals("bool", parsed.sends().name());
        assertEquals(parsed, actorClass(AnnotationExpander.expand(Parser.parse(source)))
                .actorMessageContract());
    }

    @Test void duplicatesAndMetadataDroppingStandaloneSyntaxReject() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                actor("receives payload.Input emits payload.Output emits bool", receive("return;"))));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                actor("receives payload.Input emits void", receive("return;"))));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                IMPORT + "define actor Transform emits payload.Output as alias;"));
    }

    @Test void qualifiedReceivesAndEmitContractsAreIndependentlyResolved() {
        String qualifiedReceive = "susp receive(ActorMail<payload.Input> mail): void { return; }";
        reject(actor("receives payload.Output emits bool", qualifiedReceive), "E_ACTOR_RECEIVES");
        // A message may be an object of a class from another file.
        assertDoesNotThrow(() -> check(actor("receives payload.Input", qualifiedReceive)));
        assertDoesNotThrow(() -> check(actor("receives int", receive("return;"))));
        reject(actor("receives int emits payload.Missing", receive("return;")),
                "unresolved actor pipe payload type 'payload.Missing'");
        reject(actor("receives int emits Array<payload.Missing>", receive("return;")),
                "unresolved actor pipe payload type 'payload.Missing'");
        // Declared stages can now use the checked source data codec.
        assertDoesNotThrow(() -> check(actor("receives int emits payload.Output", receive("return;"))));
        assertDoesNotThrow(() -> check(actor("receives int emits bool", receive("return;"))));
    }

    @Test void actualEmittedValueRequiresExactTypeAndAwaitedReceive() {
        String header = "receives int emits bool";
        reject(actor(header, receive("await emit(7);")), "E_ACTOR_EMITS");
        assertDoesNotThrow(() -> check(actor(header, receive("await emit(true);"))));
        reject(actor(header,
                "receive(ActorMail<int> mail): void { emit(true); }"),
                "E_ACTOR_EMITS");
    }
}
