package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unwind contract (spec ch. 25 "Unwinding"; atto-spec defer-recover-unwind-v1):
 * outside an actor, a panic bypasses catch and trap but still runs every registered defer
 * exactly once, innermost frame first, on the panicking logical stack.
 * Compatibility checked unwrap now throws an ordinary error. Exercise both
 * explicit panic! and runtime-originated Option.expect panics independently;
 * never use checked unwrap as a substitute for panic.
 */
@Timeout(30)
final class PanicUnwindDeferTest {
    @Test
    void runtimePanicRunsDefersInnermostFirstAndBypassesCatch() throws Exception {
        for (String panic : new String[] {"panic! new Error(\"panic-marker\");", "None.expect(\"panic-marker\");"}) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            PolyglotException failure = assertThrows(PolyglotException.class, () -> run("""
                    fnc inner(): void {
                      defer stdio.stdout.write("inner|");
                      %s
                      return;
                    }
                    fnc outer(): void {
                      defer stdio.stdout.write("outer|");
                      try { inner(); } catch (err) { stdio.stdout.write("caught|"); }
                      stdio.stdout.write("after|");
                      return;
                    }
                    pub fnc main(): void {
                      defer stdio.stdout.write("main");
                      outer();
                      return;
                    }
                    """.formatted(panic), output), panic);
            assertTrue(failure.getMessage().contains("panic-marker"), failure::getMessage);
            assertEquals("inner|outer|main", output.toString(StandardCharsets.UTF_8), panic);
        }
    }

    // An actor panic skips defer and finally (project ruling, 2026-12-27),
    // in receive and in the functions it calls. `%s` is the failing
    // statement; the second one makes the frame suspend before it fails.
    private static final String ACTOR_SOURCE = """
            define actor Worker as
              fnc helper(zero: int): int {
                defer stdio.stdout.write("helper-defer|");
                try { %1$s } finally { stdio.stdout.write("helper-finally|"); }
                return 1;
              }
              receive(ActorMail<int> mail): void {
                defer stdio.stdout.write("actor-defer|");
                try { %2$s val n = self.helper(0); } finally { stdio.stdout.write("actor-finally|"); }
                self.end();
                return;
              }
            end
            pub async routine main(): void {
              defer stdio.stdout.write("main-defer|");
              val a = spawn Worker();
              await a.get_ready();
              a.send(1);
              stop! a; // a failed receive restarts the actor, so it does not end by itself
              await a.get_done();
              stdio.stdout.write("done|");
              return;
            }
            """;
    private static final String[] SUSPEND = {"", "rt cooperate;"};

    @Test
    void panicInsideAnActorSkipsDeferAndFinally() throws Exception {
        for (String panic : new String[] {
                "panic! new Error(\"actor-panic\");", "None.expect(\"actor-panic\");",
                "return self.helper(zero) + 1;"}) {
            for (String suspend : SUSPEND) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                String label = panic + suspend;
                run(ACTOR_SOURCE.formatted(panic, suspend), output);
                // main is outside the actor, so its own defer still runs.
                assertEquals("done|main-defer|", output.toString(StandardCharsets.UTF_8), label);
            }
        }
    }

    @Test
    void otherExitsInsideAnActorStillRunCleanup() throws Exception {
        String all = "helper-finally|helper-defer|actor-finally|actor-defer|";
        for (String suspend : SUSPEND) {
            ByteArrayOutputStream normal = new ByteArrayOutputStream();
            run(ACTOR_SOURCE.formatted("return 2;", suspend), normal);
            assertEquals(all + "done|main-defer|", normal.toString(StandardCharsets.UTF_8));
            for (String exit : new String[] {
                    "throw! new Error(\"thrown\");", "raise! new Error(\"raised\");",
                    // Overflow is an ordinary error, not a panic.
                    "val big = 9223372036854775807; return big + 1 - zero;"}) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                run(ACTOR_SOURCE.formatted(exit, suspend), output);
                assertEquals(all + "done|main-defer|", output.toString(StandardCharsets.UTF_8), exit + suspend);
            }
        }
    }

    @Test
    void panicInALifecycleHookOrAnActorOwnedTaskSkipsCleanup() throws Exception {
        String hook = """
                on_start(): void {
                  defer stdio.stdout.write("defer|");
                  try { %s } finally { stdio.stdout.write("finally|"); }
                  return;
                }
                receive(ActorMail<int> mail): void { self.end(); return; }
                """;
        String task = """
                susp receive(ActorMail<int> mail): void {
                  let Future<int> child = task {
                    defer stdio.stdout.write("defer|");
                    try { rt cooperate; %s } finally { stdio.stdout.write("finally|"); }
                    return 1;
                  };
                  val n = await child;
                  self.end();
                  return;
                }
                """;
        for (String members : new String[] {hook, task}) {
            for (String exit : new String[] {"None.expect(\"p\");", "throw! new Error(\"t\");"}) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                String program = """
                        define actor Worker as
                        %s
                        end
                        pub async routine main(): void {
                          val a = spawn Worker();
                          await a.get_ready();
                          a.send(1);
                          stop! a;
                          await a.get_done();
                          return;
                        }
                        """.formatted(members.formatted(exit));
                // A failed start ends the actor; a failed receive restarts it.
                if (members == hook) assertThrows(PolyglotException.class, () -> run(program, output), exit + members);
                else run(program, output);
                assertEquals(exit.startsWith("throw") ? "finally|defer|" : "",
                        output.toString(StandardCharsets.UTF_8), exit + members);
            }
        }
    }

    @Test
    void panickingDeferInsideAnActorStopsOlderDefers() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertThrows(PolyglotException.class, () -> run("""
                define actor Worker as
                  receive(ActorMail<int> mail): void {
                    defer stdio.stdout.write("older|");
                    defer None.expect("defer-panic");
                    defer stdio.stdout.write("newer|");
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val a = spawn Worker();
                  await a.get_ready();
                  a.send(1);
                  await a.get_done();
                  return;
                }
                """, output));
        assertEquals("newer|", output.toString(StandardCharsets.UTF_8));
    }

    @Test
    void checkedUnwrapRemainsCatchableAndCleansUpBeforeCatch() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        run("""
                fnc inner(): void {
                  defer stdio.stdout.write("inner|");
                  None.unwrap();
                  stdio.stdout.write("unreachable|");
                  return;
                }
                fnc outer(): void {
                  defer stdio.stdout.write("outer|");
                  try { inner(); } catch (err) { stdio.stdout.write("caught|"); }
                  stdio.stdout.write("after|");
                  return;
                }
                pub fnc main(): void {
                  defer stdio.stdout.write("main");
                  outer();
                  return;
                }
                """, output);
        assertEquals("inner|caught|after|outer|main", output.toString(StandardCharsets.UTF_8));
    }

    private static void run(String sourceText, ByteArrayOutputStream output) throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .arguments(OresLanguage.ID,
                        new String[] {"--ores-capabilities=ACTOR_SPAWN,SHARED_MEMORY,STDOUT"})
                .build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, sourceText, "panic-unwind-defer.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
    }
}
