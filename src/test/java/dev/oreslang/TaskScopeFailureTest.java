package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** A failing child of a {@code task scope} also stops the scope's own body. */
@Timeout(20)
final class TaskScopeFailureTest {
    private static final String COMMON = """
            susp fnc fail_after(int ms): int { await sleep(ms); if ms > 0; do throw new Error("boom"); fi return 1; }
            fnc out(string s): void { stdio.stdout.write(s + " "); return; }
            susp fnc slow(): void { await sleep(30); out("slow"); return; }
            """;

    /** The body stops wherever it waits, and the scope ends with the child's failure. */
    @ParameterizedTest(name = "{0}")
    @MethodSource
    void aFailedChildStopsTheWaitingBody(String name, String expected, String declarations, String body) throws Exception {
        assertEquals(expected, run(declarations, body));
    }

    static List<Arguments> aFailedChildStopsTheWaitingBody() {
        return List.of(
                arguments("read", "caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      val int x = readch never;
                      out("no");
                    }
                    """),
                arguments("select", "caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(5); };
                      select { when readch never: int x -> { out("no"); } }
                    }
                    """),
                arguments("sibling", "sib caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      val Future<int> s = task { defer out("sib"); await sleep(60000); return 1; };
                      await sleep(60000);
                      out("no");
                    }
                    """),
                arguments("cancelled sibling", "heard caught:boom", "", """
                    task scope {
                      val Future<int> s = task { await sleep(60000); return 1; };
                      val Future<int> c = task { return fail_after(5); };
                      try { val int x = await c; } catch (e) { out("heard"); }
                      try { val int y = await s; } catch (e) { out("no"); }
                      out("no");
                    }
                    """),
                arguments("call", "callee caught:boom", """
                    susp fnc wait_in(Channel<int> ch): void { defer out("callee"); val int x = readch ch; return; }
                    """, """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      wait_in(never);
                      out("no");
                    }
                    """),
                arguments("loop_call", "callee caught:boom", """
                    susp fnc wait_in(Channel<int> ch): void { defer out("callee"); while (true) { val int x = readch ch; } return; }
                    """, """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      wait_in(never);
                      out("no");
                    }
                    """),
                arguments("busy", "caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      let mut int i = 0;
                      while (true) {
                        set i <- i + 1;
                        if i > 1000000; do set i <- 0; fi
                      }
                    }
                    """),
                arguments("await_sib", "caught:boom", "", """
                    task scope {
                      val Future<int> d = task { await sleep(60000); return 1; };
                      val Future<int> c = task { return fail_after(5); };
                      val int r = await d;
                      out("no");
                    }
                    """),
                arguments("await_all", "caught:boom", """
                    fnc d2(): Future<int> { return task { await sleep(60000); return 2; }; }
                    """, """
                    task scope {
                      val Future<int> c = task { return fail_after(5); };
                      val Future<int> d = task { await sleep(60000); return 1; };
                      val List<int> r = await Future.all([d, d2()]);
                      out("no");
                    }
                    """),
                arguments("accept_loop", "caught:boom", "", """
                    task scope {
                      val Channel<int> q = Channel.new<int>(4);
                      writech q, 1;
                      writech q, 2;
                      while (true) {
                        val int s = readch q;
                        val Future<int> k = task { return fail_after(s * 10); };
                      }
                    }
                    """),
                arguments("return", "9", """
                    susp fnc ret(Channel<int> ch): int { try { task scope { val Future<int> c = task { return fail_after(5); }; return readch ch; } } catch (e) { return 9; } return 8; }
                    """, """
                    out(ret(never).to_string());
                    """),
                arguments("twice", "300", "", """
                    let mut int i = 0;
                    while (i < 300) {
                      set i <- i + 1;
                      try {
                        task scope {
                          val Future<int> c = task { return fail_after(1); };
                          val int x = readch never;
                        }
                      } catch (e) {
                      }
                    }
                    out(i.to_string());
                    """),
                arguments("kept_after", "caught:boom 20", """
                    susp fnc deep(int n): int { if n < 1; do await sleep(1); return 0; fi return 1 + deep(n - 1); }
                    """, """
                    try {
                      task scope {
                        val Future<int> c = task { return fail_after(5); };
                        val int x = readch never;
                      }
                    } catch (e) {
                      val Error ce = e;
                      out("caught:" + ce.message);
                    }
                    let mut int i = 0;
                    while (i < 3) {
                      await sleep(5);
                      set i <- i + 1;
                    }
                    out(deep(20).to_string());
                    """));
    }

    /** Defers and finally blocks run, and cleanup that waits is not cut short. */
    @ParameterizedTest(name = "{0}")
    @MethodSource
    void cleanupOfAStoppedBodyRunsOnceAndInOrder(String name, String expected, String declarations, String body) throws Exception {
        assertEquals(expected, run(declarations, body));
    }

    static List<Arguments> cleanupOfAStoppedBodyRunsOnceAndInOrder() {
        return List.of(
                arguments("defer", "fin d2 d1 caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      defer out("d1");
                      if 1 < 2; do
                        defer out("d2");
                        try {
                          val int x = readch never;
                        } finally {
                          out("fin");
                        }
                      fi
                      out("no");
                    }
                    """),
                arguments("cleanup_waits", "slow caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      defer slow();
                      val int x = readch never;
                    }
                    """),
                arguments("defer_running", "x slow caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      if 1 < 2; do
                        defer slow();
                        out("x");
                      fi
                      val int x = readch never;
                      out("no");
                    }
                    """),
                arguments("finally_wait", "t fin after caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      try {
                        out("t");
                      } finally {
                        await sleep(60);
                        out("fin");
                      }
                      out("after");
                    }
                    """),
                arguments("defer_throws", "bad caught:boom", """
                    fnc bad(): void { out("bad"); if 1 < 2; do throw new Error("cleanup"); fi return; }
                    """, """
                    task scope {
                      val Future<int> c = task { return fail_after(5); };
                      defer bad();
                      val int x = readch never;
                    }
                    """),
                arguments("forof", "i1 i2 caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      for (const i of [1, 2, 3]) {
                        defer out("i" + i.to_string());
                        if i == 2; do val int x = readch never; fi
                      }
                      out("no");
                    }
                    """),
                arguments("scope_in_defer", "cd inner caught:boom", """
                    susp fnc clean(Channel<int> ch): void { try { task scope { val Future<int> k = task { return fail_after(10); }; defer out("cd"); val int x = readch ch; } } catch (e) { out("inner"); } return; }
                    """, """
                    task scope {
                      val Future<int> c = task { return fail_after(10); };
                      defer clean(never);
                      val int x = readch never;
                    }
                    """));
    }

    /** Only the failure itself can be caught, by awaiting the child or outside the scope. */
    @ParameterizedTest(name = "{0}")
    @MethodSource
    void theBodyCannotCatchTheStop(String name, String expected, String declarations, String body) throws Exception {
        assertEquals(expected, run(declarations, body));
    }

    static List<Arguments> theBodyCannotCatchTheStop() {
        return List.of(
                arguments("catch_not", "caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      try {
                        val int x = readch never;
                      } catch (e) {
                        out("bad");
                      }
                      out("no");
                    }
                    """),
                arguments("trap", "caught:boom", """
                    susp fnc wait_it(Channel<int> ch): int { return readch ch; }
                    """, """
                    task scope {
                      val Future<int> c = task { return fail_after(5); };
                      val r = trap wait_it(never);
                      out("no");
                    }
                    """),
                arguments("await_child", "saw caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      try {
                        val int x = await c;
                      } catch (e) {
                        out("saw");
                      }
                      await sleep(3000);
                      out("no");
                    }
                    """),
                arguments("sib_done", "saw caught:boom", "", """
                    task scope {
                      val Future<int> d = task { await sleep(60000); return 1; };
                      val Future<int> c = task { return fail_after(5); };
                      try {
                        val int z = await c;
                      } catch (e) {
                        out("saw");
                      }
                      val int r = await d;
                      out("no");
                    }
                    """),
                arguments("refused", "saw caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(5); };
                      try {
                        val int x = await c;
                      } catch (e) {
                        out("saw");
                      }
                      let mut int i = 0;
                      while (i < 3000) {
                        set i <- i + 1;
                        val Future<int> k = task { return 1; };
                      }
                      out("no");
                    }
                    """));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void scopesNest(String name, String expected, String declarations, String body) throws Exception {
        assertEquals(expected, run(declarations, body));
    }

    static List<Arguments> scopesNest() {
        return List.of(
                arguments("nested_outer", "inner caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      task scope {
                        val Future<int> k = task { defer out("inner"); await sleep(60000); return 1; };
                        val int x = readch never;
                      }
                      out("no");
                    }
                    """),
                arguments("nested_inner", "in:boom go", "", """
                    task scope {
                      try {
                        task scope {
                          val Future<int> c = task { return fail_after(20); };
                          val int x = readch never;
                        }
                      } catch (e) {
                        val Error ie = e;
                        out("in:" + ie.message);
                      }
                      await sleep(5);
                      out("go");
                    }
                    """),
                arguments("both", "caught:boom", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(5); };
                      task scope {
                        val Future<int> d = task { return fail_after(5); };
                        val int x = readch never;
                      }
                      out("no");
                    }
                    """));
    }

    /** A cancelled child, a supervised scope, and results that arrived first. */
    @ParameterizedTest(name = "{0}")
    @MethodSource
    void whatDoesNotStopTheBody(String name, String expected, String declarations, String body) throws Exception {
        assertEquals(expected, run(declarations, body));
    }

    static List<Arguments> whatDoesNotStopTheBody() {
        return List.of(
                arguments("cancelled_child", "still", "", """
                    task scope {
                      val Future<int> c = task { return fail_after(60000); };
                      await sleep(5);
                      c.cancel();
                      await sleep(20);
                      out("still");
                    }
                    """),
                arguments("supervise", "kept", "", """
                    task scope supervise {
                      val Future<int> c = task { return fail_after(5); };
                      await sleep(30);
                      out("kept");
                    }
                    """),
                arguments("ready_result", "7 caught:boom", "", """
                    val Channel<int> two = Channel.new<int>(2);
                    writech two, 7;
                    task scope {
                      val Future<int> c = task { return fail_after(20); };
                      out((readch two).to_string());
                      val int y = readch two;
                    }
                    """));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void aStoppedReadTakesNoItem(String name, String expected, String declarations, String body) throws Exception {
        assertEquals(expected, run(declarations, body));
    }

    static List<Arguments> aStoppedReadTakesNoItem() {
        return List.of(
                arguments("item_kept", "caught:boom 5", "", """
                    try {
                      task scope {
                        val Future<int> c = task { return fail_after(20); };
                        val int x = readch never;
                      }
                    } catch (e) {
                      val Error ce = e;
                      out("caught:" + ce.message);
                    }
                    writech never, 5;
                    out((readch never).to_string());
                    """));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void cancellingTheTaskStillUnwindsTheScope(String name, String expected, String declarations, String body) throws Exception {
        // The child is told first, and then both clean up at the same time.
        String seen = run(declarations, body);
        assertTrue(seen.equals(expected) || seen.equals("kid bd gone"), seen);
    }

    static List<Arguments> cancellingTheTaskStillUnwindsTheScope() {
        return List.of(
                arguments("cancel_whole", "bd kid gone", "", """
                    val Future<int> w = task { task scope { val Future<int> c = task { defer out("kid"); await sleep(60000); return 1; }; defer out("bd"); val int x = readch never; } return 1; };
                    await sleep(20);
                    w.cancel();
                    val how = await w.get_done();
                    out("gone");
                    """));
    }

    @Test
    void aPanickingChildStopsTheBodyToo() {
        Throwable failure = assertThrows(Throwable.class, () -> run("", """
                task scope {
                  val Future<int> c = task { await sleep(5); panic("lost"); return 1; };
                  val int x = readch never;
                }
                """));
        assertTrue(failure.getMessage().contains("lost"), failure::getMessage);
    }

    private static String run(String declarations, String body) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID,
                        COMMON + declarations + """
                                susp fnc body(Channel<int> never): void {
                                """ + body + """
                                  return;
                                }
                                pub suspends routine main(): void {
                                  val Channel<int> never = Channel.new<int>(1);
                                  try { body(never); } catch (e) { val Error failure = e; out("caught:" + failure.message); }
                                  return;
                                }
                                """,
                        "task-scope-failure.atto")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return String.join(" ", output.toString(StandardCharsets.UTF_8).trim().split(" +"));
    }
}
