package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.CapabilityChecker;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An actor may use a class of its own file, as if it had imported it (decided 2027-01-01). */
@Timeout(60)
final class ActorFileClassesTest {
    private static String output(String program) throws Exception {
        var out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder("ores", program, "main.atto").build());
        }
        return out.toString(StandardCharsets.UTF_8).strip();
    }

    private static final String CLASSES = """
            define class Shape as
              pub let int size = 1;
              pub area(): int { return self.size; }
            end
            define class Square extends Shape as
              pub area(): int { return self.size * self.size; }
            end
            pub define class Box as
              pub let int n;
              pub constructor(int n) { self.n = n; }
            end
            define class Tool as
              pub static fnc twice(int n): int { return n + n; }
              pub static fnc square(int n): Square {
                let mut s = new Square();
                s.size = n;
                return s;
              }
            end
            """;

    private static String actor(String kind, String body) {
        return CLASSES + """
                define %s A as
                  %s(ActorMail<int> mail): void {
                    val int n = mail.value;
                    %s
                  }
                end
                pub susp fnc main(): void {
                  val a = spawn A();
                  a.send(3);
                  stop! a;
                  await a.get_done();
                  return;
                }
                """.formatted(kind, body.contains("await") ? "susp receive" : "receive", body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"actor", "serial actor", "isoactor"})
    void anActorUsesClassesOfItsFile(String kind) throws Exception {
        assertEquals("6 3 9", output(actor(kind, """
                val b = new Box(n);
                val q = Tool.square(n);
                stdio.println(to_string(Tool.twice(n)) + " " + to_string(b.n) + " " + to_string(q.area()));
                """)));
    }

    /** An untrusted actor may not print, so this only shows that such a program is allowed and ends. */
    @Test
    void anUntrustedActorUsesClassesOfItsFile() throws Exception {
        String program = actor("untrusted actor", "val int area = Tool.square(n).area() + new Box(n).n;");
        assertDoesNotThrow(() -> CapabilityChecker.check(Parser.parse(program), IsolatePolicy.developer()));
        assertEquals("", output(program));
    }

    @Test
    void theClassMayStandBelowTheActorAndCrossAWait() throws Exception {
        assertEquals("4", output("""
                define actor A as
                  susp receive(ActorMail<int> mail): void {
                    let mut c = new Counter(mail.value);
                    await process.sleep_async(1);
                    c.more();
                    stdio.println(to_string(c.n));
                  }
                end
                pub susp fnc main(): void {
                  val a = spawn A();
                  a.send(3);
                  stop! a;
                  await a.get_done();
                  return;
                }
                pub define class Counter as
                  pub let int n;
                  pub constructor(int n) { self.n = n; }
                  pub more(): void { set self.n <- self.n + 1; }
                end
                """));
    }

    /** What the class does counts as done by the actor, wherever in the class it stands. */
    @ParameterizedTest
    @ValueSource(strings = {
            "pub static fnc make(): Spy { stdio.println(\"out\"); return new Spy(); } | Spy.make()",
            "pub look(): int { stdio.println(\"out\"); return 1; } | new Spy()",
            "pub constructor() { stdio.println(\"out\"); } | new Spy()",
    })
    void aClassCannotDoWhatAnUntrustedActorMayNot(String test) {
        String[] parts = test.split(" \\| ");
        String program = """
                pub define class Spy as
                  %s
                end
                define %s A as
                  receive(ActorMail<int> mail): void { val s = %s; }
                end
                """;
        String trusted = program.formatted(parts[0], "actor", parts[1]);
        String untrusted = program.formatted(parts[0], "untrusted actor", parts[1]);
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(untrusted)));
        assertDoesNotThrow(() -> CapabilityChecker.check(Parser.parse(trusted), IsolatePolicy.developer()));
        var denied = assertThrows(SecurityException.class,
                () -> CapabilityChecker.check(Parser.parse(untrusted), IsolatePolicy.developer()));
        assertTrue(denied.getMessage().contains("STDOUT"), denied::getMessage);
    }

    /** The decision is about functions and classes. */
    @Test
    void interfacesAliasesAndModulesOfTheFileStayOutside() {
        String use = "define actor A as\n  pub run(%s p): void { return; }\nend\n";
        for (String[] bad : new String[][]{
                {"define interface Named as\n  fnc id(): int;\nend\n" + use.formatted("Named"), "same-file interface 'Named'"},
                {"type Payload = int;\n" + use.formatted("Payload"), "same-file type alias 'Payload'"},
                {"define module m as\n  pub fnc one(): int { return 1; }\nend\n"
                        + "define actor A as\n  pub run(): int { return m.one(); }\nend\n", "module 'm'"},
        }) {
            var refused = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(bad[0])));
            assertTrue(refused.getMessage().contains(bad[1]), refused::getMessage);
        }
    }
}
