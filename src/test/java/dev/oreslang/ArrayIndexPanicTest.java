package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** {@code a[i]} with an index outside the array is a panic: no catch, trap or recover handles it (atto-spec chapter 17). */
@Timeout(60)
final class ArrayIndexPanicTest {
    private static final String[] BAD = {"items[at] = 9;", "stdio.println(items[at]);", "items[at] += 9;"};

    private static void run(String source, ByteArrayOutputStream output) throws Exception {
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder("ores", source, "main.atto").build());
        }
    }

    private static String text(String source) throws Exception {
        var output = new ByteArrayOutputStream();
        run(source, output);
        return output.toString(StandardCharsets.UTF_8);
    }

    private static void panics(String source, String expected) {
        var output = new ByteArrayOutputStream();
        var failure = assertThrows(PolyglotException.class, () -> run(source, output), source);
        assertTrue(failure.getMessage().contains("index 3 outside length 3"), failure::getMessage);
        assertEquals(expected, output.toString(StandardCharsets.UTF_8), source);
    }

    @Test void catchDoesNotSeeIt() {
        for (String bad : BAD) {
            panics("""
                    pub fnc main(): void {
                      val Array<int> items = [1, 2, 3];
                      let at = items.size;
                      try { %s } catch (e) { stdio.println("caught"); } finally { stdio.println("finally"); }
                      stdio.println("after");
                      return;
                    }
                    """.formatted(bad), "finally\n");
        }
    }

    @Test void catchAroundACallDoesNotSeeIt() {
        for (String bad : BAD) {
            for (String wait : new String[] {"", "rt cooperate;"}) {
                panics("""
                        susp fnc inner(): void {
                          defer stdio.println("defer");
                          val Array<int> items = [1, 2, 3];
                          let at = items.size;
                          %s
                          %s
                          return;
                        }
                        pub susp fnc main(): void {
                          try { inner(); } catch (e) { stdio.println("caught"); }
                          stdio.println("after");
                          return;
                        }
                        """.formatted(wait, bad), "defer\n");
            }
        }
    }

    @Test void trapDoesNotSeeIt() {
        panics("""
                fnc pick(int at): int { val Array<int> items = [1, 2, 3]; return items[at]; }
                pub fnc main(): void {
                  match trap! pick(3) over
                    on Ok(value) -> { stdio.println("ok"); }
                    on Err(failure) -> { stdio.println("trapped"); }
                  end
                  return;
                }
                """, "");
    }

    @Test void anActorRunsNoCleanup() throws Exception {
        for (String bad : BAD) {
            assertEquals("done\n", text("""
                    define actor Worker as
                      receive(ActorMail<int> mail): void {
                        defer stdio.println("defer");
                        val Array<int> items = [1, 2, 3];
                        let at = items.size;
                        try { %s } catch (e) { stdio.println("caught"); } finally { stdio.println("finally"); }
                        stdio.println("after");
                        return;
                      }
                    end
                    pub async routine main(): void {
                      val a = spawn Worker();
                      await a.get_ready();
                      a.send(1);
                      stop! a;
                      await a.get_done();
                      stdio.println("done");
                      return;
                    }
                    """.formatted(bad)), bad);
        }
    }

    /** Control: these stay ordinary errors. */
    @Test void ordinaryErrorsAreStillCaught() throws Exception {
        for (String ordinary : new String[] {
                "stdio.println(Integer.div_trunc(1, zero));",
                "val big = 9223372036854775807; stdio.println(big + 1 - zero);",
                "throw! new Error(\"thrown\");", "stdio.println(items.get(3));"}) {
            assertEquals("caught\n", text("""
                    pub fnc main(): void {
                      val Array<int> items = [1, 2, 3];
                      val zero = items.size - 3;
                      try { %s } catch (e) { stdio.println("caught"); }
                      return;
                    }
                    """.formatted(ordinary)), ordinary);
        }
    }

    @Test void anElementIsUpdatedInPlace() throws Exception {
        assertEquals("42 18 7\n", text("""
                define class Box as
                  pub val Array<int> items = [10, 20, 7];
                end
                pub fnc main(): void {
                  val box = new Box();
                  val at = 1;
                  box.items[0] += 32;
                  box.items[at] -= 2;
                  stdio.println(to_string(box.items[0]) + " " + to_string(box.items[1]) + " " + to_string(box.items[2]));
                  return;
                }
                """));
    }

    /** The target is written twice in the lowered form, so an index with an effect of its own stays refused. */
    @Test void aCallAsIndexIsRefused() {
        var failure = assertThrows(PolyglotException.class, () -> text("""
                fnc next(): int { stdio.println("next"); return 0; }
                pub fnc main(): void { val Array<int> items = [1]; items[next()] += 1; return; }
                """));
        assertTrue(failure.getMessage().contains("names or literals"), failure::getMessage);
    }
}
