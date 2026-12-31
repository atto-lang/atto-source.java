package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code self.field} is allowed only in an actor that handles one message at a
 * time ({@code define serial actor}). Every other actor uses handle_state.
 */
@Timeout(60)
final class DirectActorStateTest {
    private static String counter(String head, String members) {
        return """
                %s Counter as
                  let int count = 0;
                %s
                end
                """.formatted(head, members);
    }

    private static String receive(String body) {
        return "  receive(ActorMail<int> mail): void {\n    " + body + "\n    return;\n  }";
    }

    private static void admitted(String source) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source), source);
    }

    private static void sealed(String source) {
        IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source), source);
        String message = refusal.getMessage();
        for (String part : new String[] {"E_SEALED", "'Counter'", "'count'",
                "handle_state(critical-read", "handle_state(critical-write", "define serial actor Counter"}) {
            assertTrue(message.contains(part), () -> part + " missing from: " + message);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "self.count = mail.value;",
            "self.count += mail.value;",
            "val seen = self.count;",
            "self.count = self.count + 1;",
            "if self.count > 0; do self.end(); fi",
    })
    void onlyASerialActorReadsOrWritesItsStateDirectlyInReceive(String body) {
        // The serial form shows that nothing else is wrong with the body.
        admitted(counter("define serial actor", receive(body)));
        sealed(counter("define actor", receive(body)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "  on_start(): void { self.count = 1; return; }",
            "  tear_down(): void { val last = self.count; return; }",
            "  read_count(): int { return self.count; }",
    })
    void theRuleAlsoHoldsOutsideReceive(String member) {
        String members = member + "\n" + receive("");
        admitted(counter("define serial actor", members));
        sealed(counter("define actor", members));
    }

    @Test void aPrivateHeapDoesNotMakeAnActorSerial() {
        String members = receive("self.count = mail.value;");
        admitted(counter("define serial isoactor", members));
        sealed(counter("define isoactor", members));
    }

    @Test void aCapacityOfOneIsNotSerial() {
        String members = receive("self.count = 1;");
        admitted(counter("define serial http actor", members));
        sealed(counter("define http actor",
                "  int requestConcurrency = 1;\n  int messageConcurrency = 1;\n" + members));
    }

    @Test void anUnusedFieldAndAnOrdinaryClassAreUnaffected() {
        admitted(counter("define actor", receive("self.send(mail.value);")));
        admitted("""
                define class Cell as
                  pub let int count = 0;
                  pub add(int n): void { self.count = self.count + n; return; }
                end
                """);
    }

    private static String run(String actor) throws Exception {
        String source = actor + """
                pub async routine main(): void {
                  val counter = spawn Counter();
                  await counter.get_ready();
                  counter.send(3);
                  counter.send(4);
                  val first = (await counter.outputs.next()).value.unwrap();
                  val second = (await counter.outputs.next()).value.unwrap();
                  stdio.stdout.write(first.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(second.value);
                  counter.send(0);
                  await counter.get_done();
                  return;
                }
                """;
        var output = new ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "direct-actor-state.atto").build());
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test void theSerialFormAndTheGuardedFormOfOneCounterAgree() throws Exception {
        String serial = """
                define serial actor Counter as
                  let int count = 0;
                  receive(ActorMail<int> mail): void {
                    if mail.value == 0; do self.end(); return; fi
                    self.count = self.count + mail.value;
                    self.send(self.count);
                    return;
                  }
                end
                """;
        String guarded = """
                define actor Counter as
                  state { let int count = 0; }
                  receive(ActorMail<int> mail): void {
                    if mail.value == 0; do self.end(); return; fi
                    self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                    self.send(self.handle_state(critical-read |s| -> s.count));
                    return;
                  }
                end
                """;
        assertEquals("3|7", run(serial));
        assertEquals("3|7", run(guarded));
    }
}
