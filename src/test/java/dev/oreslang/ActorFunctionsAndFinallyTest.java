package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.CapabilityChecker;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An actor calls functions of its file, and an error from {@code finally} while another is on its way. */
@Timeout(60)
final class ActorFunctionsAndFinallyTest {
    private static String output(String program) throws Exception {
        var out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder("ores", program, "main.atto").build());
        }
        return out.toString(StandardCharsets.UTF_8).strip();
    }

    /** One actor per message, so that a failed one cannot answer for another. */
    private static String actor(String declarations, String body) {
        return declarations + """
                define actor A as
                  state { let int seen = 0; }
                  %s(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.seen += 1; });
                    %s
                    stdio.println("went on");
                  }
                end
                susp fnc one(int n): void {
                  val a = spawn A();
                  a.send(n);
                  stop! a;
                  await a.get_done();
                  return;
                }
                pub susp fnc main(): void {
                  await one(0);
                  await one(1);
                  stdio.println("end");
                  return;
                }
                """.formatted(body.contains("await") ? "susp receive" : "receive", body);
    }

    @Test
    void anActorCallsFunctionsThatCallFunctions() throws Exception {
        assertEquals("21\nwent on\n22\nwent on\nend", output(actor("""
                fnc twice(int n): int { return n + n; }
                fnc more(int n): int { return twice(n + 10) + 1 - n; }
                """, "stdio.println(to_string(more(n)));")));
    }

    @Test
    void aFunctionCannotDoWhatTheActorMayNot() {
        var program = Parser.parse("""
                fnc inner(): void { val id = process.context_id; return; }
                fnc outer(): void { inner(); return; }
                define untrusted actor A as
                  pub run(): void { outer(); return; }
                end
                """);
        var denied = assertThrows(SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));
        assertTrue(denied.getMessage().contains("PROCESS_INFO"), denied::getMessage);
    }

    @Test
    void theProgramIsNotStartedAgainFromAnActor() {
        var refused = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(actor("", "main();"))));
        assertTrue(refused.getMessage().contains("entry point"), refused::getMessage);
    }

    @Test
    void outsideAnActorTheSecondErrorReplacesTheFirst() throws Exception {
        assertEquals("second\nonly\nfirst", output("""
                fnc both(): void { try { throw! new Error("first"); } finally { throw! new Error("second"); } }
                fnc only(): void { try { val int n = 1; } finally { throw! new Error("only"); } }
                fnc kept(): void {
                  try { throw! new Error("first"); } finally { try { throw! new Error("inner"); } catch (e) { } }
                }
                pub fnc main(): void {
                  try { both(); } catch (e) { stdio.println(e.message); }
                  try { only(); } catch (e) { stdio.println(e.message); }
                  try { kept(); } catch (e) { stdio.println(e.message); }
                  return;
                }
                """));
    }

    /** With 0 nothing else is on its way, so the error is an ordinary one. With 1 the turn ends. */
    @ParameterizedTest
    @ValueSource(strings = {
            "try { if n > 0 do throw! new Error(\"first\"); fi } finally { throw! new Error(\"second\"); }",
            "fails(n);",
            "try { await process.sleep_async(1); if n > 0 do throw! new Error(\"first\"); fi } finally { throw! new Error(\"second\"); }",
            "try { if n > 0 do throw! new Error(\"first\"); fi } finally { await process.sleep_async(1); throw! new Error(\"second\"); }",
    })
    void insideAnActorTheSecondErrorIsAPanic(String failing) throws Exception {
        assertEquals("caught\nwent on\nend", output(actor("""
                fnc fails(int n): void {
                  try { if n > 0 do throw! new Error("first"); fi } finally { throw! new Error("second"); }
                }
                """, "try { " + failing + " } catch (e) { stdio.println(\"caught\"); } finally { val int x = n; }")));
    }

    @Test
    void anErrorThatFinallyCatchesItselfIsNoSecondOne() throws Exception {
        assertEquals("first\nwent on\nfirst\nwent on\nend", output(actor("", """
                try {
                  try { throw! new Error("first"); } finally { try { throw! new Error("inner"); } catch (e) { } }
                } catch (e) { stdio.println(e.message); }
                """)));
    }
}
