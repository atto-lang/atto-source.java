package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * No actor may name its state directly as {@code self.field}, serial actors
 * included. State is read and written only through handle_state.
 */
@Timeout(60)
final class DirectActorStateTest {
    private static String counter(String head, String members) { return counter(head, "", members); }

    private static String counter(String head, String fields, String members) {
        return """
                %s Counter as
                  state { let int count = 0;%s }
                %s
                end
                """.formatted(head, fields, members);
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
                "handle_state(critical-read", "critical-write"}) {
            assertTrue(message.contains(part), () -> part + " missing from: " + message);
        }
    }

    private static final String[] HEADS = {
            "define actor", "define serial actor", "define isoactor", "define serial isoactor",
            "define shared serial actor", "define http actor", "define serial http actor"};

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "self.count = mail.value; # self.handle_state(critical-write |s| -> { s.count = mail.value; });",
            "self.count += mail.value; # self.handle_state(critical-write |s| -> { s.count += mail.value; });",
            "val seen = self.count; # val seen = self.handle_state(critical-read |s| -> s.count);",
            "self.count = self.count + 1; # self.handle_state(critical-write |s| -> { s.count = s.count + 1; });",
            "if self.count > 0; do self.end(); fi # if self.handle_state(critical-read |s| -> s.count) > 0; do self.end(); fi",
    })
    void noActorReadsOrWritesItsStateDirectlyInReceive(String direct, String guarded) {
        for (String head : HEADS) {
            // The guarded form shows that nothing else is wrong with the body.
            admitted(counter(head, receive(guarded)));
            sealed(counter(head, receive(direct)));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', value = {
            "on_start(): void { self.count = 1; return; } # on_start(): void { self.handle_state(critical-write |s| -> { s.count = 1; }); return; }",
            "tear_down(): void { val last = self.count; return; } # tear_down(): void { val last = self.handle_state(critical-read |s| -> s.count); return; }",
            "read_count(): int { return self.count; } # read_count(): int { return self.handle_state(critical-read |s| -> s.count); }",
    })
    void theRuleAlsoHoldsOutsideReceive(String direct, String guarded) {
        for (String head : HEADS) {
            admitted(counter(head, guarded + "\n" + receive("")));
            sealed(counter(head, direct + "\n" + receive("")));
        }
    }

    @Test void aGuardMayUseItsFieldsBuiltInMapsAndLists() throws Exception {
        String actor = """
                define serial actor Counter as
                  state {
                    let Map<string, int> totals;
                    let List<int> seen;
                    let int count = 0;
                  }
                  on_start(): void {
                    val totals = Map.of<string, int>();
                    val List<int> seen = [];
                    self.handle_state(critical-write |s| -> { s.totals = totals; s.seen = seen; });
                    return;
                  }
                  receive(ActorMail<int> mail): void {
                    if mail.value == 0; do self.end(); return; fi
                    self.handle_state(critical-write |s| -> {
                      s.count = s.count + mail.value;
                      s.totals.set("sum", s.count);
                      s.seen.add(mail.value);
                    });
                    val sum = self.handle_state(critical-read |s| -> s.totals.get_optional("sum"));
                    self.send(sum.unwrap() * 10 + self.handle_state(critical-read |s| -> s.seen.size));
                    return;
                  }
                end
                """;
        assertEquals("31|72", run(actor));
        for (String[] refused : new String[][] {
                {"s.seen.add(mail.value);", "self.seen.add(mail.value);", "not 'self'"},
                {"s.seen.add(mail.value);", "s.seen.missing(mail.value);", "unknown collection member 'missing'"},
                {"s.seen.add(mail.value);", "s.count.set(1, 2);", "set"},
                {"s.seen.add(mail.value);", "s.seen.add(self.end());", "not 'self'"},
                {"s.seen.add(mail.value);", "s.seen.add(helper());", "helper"},
                {"critical-read |s| -> s.seen.size", "critical-read |s| -> s.seen.pop().unwrap()", "critical-read cannot change"},
                {"critical-read |s| -> s.totals.get_optional(\"sum\")", "critical-read |s| -> s.totals.put(\"sum\", 1)",
                        "critical-read cannot change"},
        }) {
            assertTrue(actor.contains(refused[0]), refused[0]);
            IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(actor.replace(refused[0], refused[1])), refused[1]);
            assertTrue(refusal.getMessage().contains(refused[2]), refusal::getMessage);
        }
    }

    /** A user class may be called Map; what its methods do decides if a guard may call them. */
    @Test void aGuardCallsAMethodOfAUserClassThatFinishesAtOnce() {
        String program = """
                define class Map as
                  pub set(int a, int b): void { BODY }
                end
                define class Box as
                  pub set(int a, int b): void { BODY }
                end
                define actor Relay as
                  state {
                    val ActorRef<Counter> child = spawn Counter();
                    let TYPE box = new TYPE();
                  }
                  receive(ActorMail<int> mail): void {
                    self.handle_state(critical-write |s| -> { CALL });
                    return;
                  }
                end
                """ + counter("define actor", receive(""));
        for (String type : new String[] {"Map", "Box"}) {
            String calls = program.replace("TYPE", type).replace("CALL", "s.box.set(1, 2);");
            OresCompiler.parseAndTypeCheck(calls.replace("BODY", "return;"));
            IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class, () ->
                    OresCompiler.parseAndTypeCheck(calls.replace("BODY", "val c = spawn Counter(); return;")));
            assertTrue(refusal.getMessage().contains("unproved runtime effect spawn"), refusal::getMessage);
        }
        IllegalArgumentException send = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheck(program.replace("TYPE", "Box").replace("BODY", "return;")
                        .replace("CALL", "s.child.send(1);")));
        assertTrue(send.getMessage().contains("not proven to finish at once"), send::getMessage);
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

    private static final String SERIAL_VALUE = """
            define serial actor Counter as
              state { let int count: 5; }
              receive(ActorMail<int> input): void {
                if input.value == 0; do self.end(); return; fi
                val result = handle_state(critical-write |view| -> {
                  view.count = view.count + input.value * 2;
                  view.count;
                });
                self.send(result);
                return;
              }
            end
            """;

    @Test void bareGuardReturnsTheCommittedScalarAndRetainsItForTheNextMail() throws Exception {
        admitted(SERIAL_VALUE);
        assertEquals("11|19", run(SERIAL_VALUE));
    }

    @Test void aBareValueGuardRequiresAnOwnedSerialScalarLoan() {
        for (String invalid : new String[] {
                SERIAL_VALUE.replace("serial actor", "actor"),
                SERIAL_VALUE.replace("let int", "val int"),
                SERIAL_VALUE.replace(": void {", ": void using state.read {"),
                SERIAL_VALUE.replace("val result", "let result"),
                SERIAL_VALUE.replace("|view|", "|input|"),
                SERIAL_VALUE.replace("input.value * 2", "input"),
                SERIAL_VALUE.replace("input.value * 2", "self.count"),
                SERIAL_VALUE.replace("view.count;", "view;"),
                SERIAL_VALUE.replace("view.count;", "self.send(1); view.count;"),
                SERIAL_VALUE.replace("view.count;", "await process.sleep_async(1); view.count;"),
                SERIAL_VALUE.replace("val result = ", "val result = || -> ")
        }) assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(invalid), invalid);
    }

    @Test void everyGuardedFormOfOneCounterAgrees() throws Exception {
        String block = """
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
        String plain = block.replace("state { let int count = 0; }", "let int count = 0;");
        assertNotEquals(block, plain);
        for (String kind : new String[] {"define actor", "define serial actor"}) {
            assertEquals("3|7", run(block.replace("define actor", kind)));
            var error = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(plain.replace("define actor", kind)));
            assertTrue(error.getMessage().contains("E_ACTOR_FIELD"), error::getMessage);
        }
    }

    private static final String WRITE = "self.handle_state(critical-write |s| -> { s.count = mail.value; });";

    @Test void aGuardOverAPlainFieldDoesNotOpenItToDirectAccess() {
        for (String head : HEADS) {
            admitted(counter(head, receive(WRITE)));
            for (String direct : new String[] {"self.count = 1;", "val seen = self.count;", "self.count += 1;"}) {
                IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                        () -> OresCompiler.parseAndTypeCheck(counter(head, receive(WRITE + direct))), direct);
                assertTrue(refusal.getMessage().contains("E_SEALED"), refusal::getMessage);
                assertTrue(refusal.getMessage().contains("'count'"), refusal::getMessage);
            }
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
            String step = " val int step = 2;";
            admitted(counter(head, step, receive("self.handle_state(critical-write |s| -> { s.count = s.step; });")));
            IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(counter(head, step, receive(refused[0]))), refused[0]);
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
                  state { let int count = 0; }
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
