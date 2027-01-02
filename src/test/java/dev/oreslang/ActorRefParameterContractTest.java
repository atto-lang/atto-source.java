package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** An ActorRef is a handle that only the runtime makes (atto-spec actor-isolation-types-v1). */
final class ActorRefParameterContractTest {
    private static String source(String name) throws Exception {
        return Files.readString(Path.of("tests/fixtures/actor-ref-contract-v1", name + ".atto"));
    }

    @Test
    void aTypedFunctionSendsThroughTheHandle() throws Exception {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(source("accept-alias-typed-function"))));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).out(output)
                .option("engine.WarnInterpreterOnly", "false").build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source("accept-typed-function"), "typed.atto").build());
        }
        assertEquals("actorref-ok", output.toString(StandardCharsets.UTF_8));
    }

    @Test
    void collectionsOfHandlesAreStillConstructed() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define actor Cart as
                end
                pub fnc carts(): int {
                  val all = new Array<ActorRef<Cart>>();
                  return all.size;
                }
                """)));
    }

    @ParameterizedTest
    @CsvSource({
        "reject-new-actor-ref, E_ACTOR_REF_FORGED",
        "reject-alias-new-actor-ref, E_ACTOR_REF_FORGED",
        "reject-generic-capability-coercion, argument 1",
        "reject-nested-generic-capability-coercion, argument 1",
        "reject-ref-shadow-class, reserved actor protocol type",
        "reject-ref-shadow-interface, reserved actor protocol type",
        "reject-ref-shadow-alias, reserved actor protocol type",
        "reject-direct-actor-method, unknown ActorRef callable member",
        "reject-other-actor-type, argument 1"})
    void handlesCannotBeForgedShadowedOrReplaced(String fixture, String message) throws Exception {
        String source = source(fixture);
        var failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)), fixture);
        assertTrue(failure.getMessage().contains(message), failure::getMessage);
    }
}
