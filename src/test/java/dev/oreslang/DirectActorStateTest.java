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
        String plain = guarded.replace("state { let int count = 0; }", "let int count = 0;");
        assertNotEquals(guarded, plain);
        assertEquals("3|7", run(plain));
        // A serial actor may mix both forms over one field.
        assertEquals("3|7", run(plain.replace("define actor", "define serial actor")
                .replace("self.send(self.handle_state(critical-read |s| -> s.count));", "self.send(self.count);")));
    }

    private static final String WRITE = "self.handle_state(critical-write |s| -> { s.count = mail.value; });";

    @Test void aGuardOverAPlainFieldDoesNotOpenItToDirectAccess() {
        admitted(counter("define actor", receive(WRITE)));
        for (String direct : new String[] {"self.count = 1;", "val seen = self.count;", "self.count += 1;"}) {
            admitted(counter("define serial actor", receive(WRITE + direct)));
            IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(counter("define actor", receive(WRITE + direct))), direct);
            assertTrue(refusal.getMessage().contains("E_SEALED"), refusal::getMessage);
            assertTrue(refusal.getMessage().contains("'count'"), refusal::getMessage);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"define actor", "define serial actor"})
    void aGuardOverPlainFieldsKeepsEveryOtherGuardRule(String head) {
        for (String[] refused : new String[][] {
                {"self.handle_state(critical-read |s| -> { s.count = 1; });", "critical-read cannot assign"},
                {"self.handle_state(critical-write |s| -> { s.missing = 1; });", "has no state field 'missing'"},
                {"self.handle_state(critical-write |s| -> { s.step = 1; });", "step"},
                {"val f = || -> self.handle_state(critical-read |s| -> s.count);", "inside a closure or task"},
                {"self.handle_state(critical-write |s| -> { s.count = true; });", ""},
        }) {
            String step = "  val int step = 2;\n";
            admitted(counter(head, step + receive("self.handle_state(critical-write |s| -> { s.count = s.step; });")));
            IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(counter(head, step + receive(refused[0]))), refused[0]);
            assertTrue(refusal.getMessage().contains(refused[1]), refusal::getMessage);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"receive(ActorMail<int> mail): void { return; }", "tear_down(): void { return; }",
            "on_start(): void { return; }", "on_panic(): void { return; }"})
    void anOutOfLineMethodCannotBeAnActorEntryPoint(String method) {
        String actor = counter("define actor", receive(""));
        admitted(actor + "mtd (self: Counter) helper(): void { return; }");
        IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(actor + "mtd (self: Counter) " + method));
        assertTrue(refusal.getMessage().contains("must be declared inside actor Counter"), refusal::getMessage);
    }

    @Test void aForwardActorDeclarationIsCompletedByItsDefinition() {
        String actor = counter("define actor", receive(""));
        admitted("declare actor Counter;\n" + actor);
        admitted("declare pub actor Counter;\npub " + actor);
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("declare pub actor Counter;\n" + actor));
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("declare actor Counter;\ndeclare actor Counter;\n" + actor));
    }

    /** atto-platform-conformance actors/pass/188-critical-read-write, with both receiver spellings (187). */
    @Test void outOfLineMethodsGuardPlainFields() throws Exception {
        String program = """
                declare actor Counter;
                define actor Counter as
                  let int count = 0;
                  receive(ActorMail<int> mail): void {
                    if mail.value == 0; do self.end(); return; fi
                    self.increment(mail.value);
                    self.send(self.current());
                    return;
                  }
                end
                mtd (mut self: Counter) increment(int value): void {
                  self.handle_state(critical-write |s| -> { s.count = s.count + value; });
                  return;
                }
                mtd (self: Counter) current(): int {
                  return self.handle_state(critical-read |s| -> s.count);
                }
                """;
        assertEquals("3|7", run(program));
        String typeFirst = program.replace("(mut self: Counter)", "(Counter self)").replace("(self: Counter)", "(Counter self)");
        assertEquals(2, typeFirst.split("\\(Counter self\\)", -1).length - 1);
        assertEquals("3|7", run(typeFirst));
    }

    @Test void eachTypeFirstReceiverBelongsToItsOwnActor() {
        String two = counter("define actor", receive("val x = self.next();"))
                + counter("define actor", receive("")).replace("Counter", "Other");
        admitted(two + "mtd (Counter self) next(): int { return 1; }");
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(two + "mtd (Other self) next(): int { return 1; }"));
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(two + "mtd (Missing self) next(): int { return 1; }"));
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(two + "mtd (Counter other) next(): int { return 1; }"));
    }

    @Test void aClassTakesATypeFirstReceiverToo() {
        admitted("""
                define class Cell as
                  pub let int count = 0;
                end
                pub mtd (Cell self) read(): int { return self.count; }
                pub fnc main(): int { val c = new Cell(); return c.read(); }
                """);
    }
}
