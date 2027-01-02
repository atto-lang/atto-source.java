package dev.oreslang.runtime;

import dev.oreslang.compiler.ActorProgramAotCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Programs with ordinary actors, compiled directly and run without an interpreter. */
@Timeout(60)
final class CompiledActorProgramTest {
    @TempDir Path root;
    private int programs;

    private record Result(int status, List<String> lines, String errors) { }

    @SuppressWarnings("unchecked")
    private Result run(String source) throws Exception {
        Path entry = Files.writeString(root.resolve("program" + programs + ".atto"), source);
        Path classes = root.resolve("classes" + programs++);
        var generated = ActorProgramAotCompiler.compile(entry, Map.of(), classes);
        for (String java : generated.javaSources().values()) {
            assertFalse(java.contains("dev.oreslang.nodes"), "the interpreter");
            assertFalse(java.contains("Ast."), "the syntax tree");
        }
        try (var loader = new URLClassLoader(new URL[]{classes.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> program = loader.loadClass(generated.binaryName());
            var actors = (List<CompiledActorGuest.ActorDescriptor>) program.getMethod("actors").invoke(null);
            var start = program.getMethod("start", CompiledActorGuest.class);
            var out = new ByteArrayOutputStream();
            var err = new ByteArrayOutputStream();
            int status = CompiledActorGuest.run(new String[0], actors, host -> {
                try { return (CompiledFrame) start.invoke(null, host); }
                catch (java.lang.reflect.InvocationTargetException failure) {
                    throw failure.getCause() instanceof Exception cause ? cause : failure;
                }
            }, new PrintStream(out, false, StandardCharsets.UTF_8), new PrintStream(err, false, StandardCharsets.UTF_8));
            return new Result(status, out.toString(StandardCharsets.UTF_8).lines().toList(), err.toString(StandardCharsets.UTF_8));
        }
    }

    private void refused(String source, String reason) throws Exception {
        Path entry = Files.writeString(root.resolve("program" + programs + ".atto"), source);
        Path classes = root.resolve("classes" + programs++);
        var refusal = assertThrows(IllegalArgumentException.class,
                () -> ActorProgramAotCompiler.compile(entry, Map.of(), classes));
        assertTrue(refusal.getMessage().contains(reason), refusal::toString);
        assertFalse(Files.exists(classes), "a refused program leaves no files");
    }

    /** %s stands where a message fails. */
    private static final String COUNTER = """
            define actor Counter as
              state {
                let int total = 0;
                let String log = "";
                val bool loud = true;
              }
              private init(int first, String name): void using state.write {
                self.handle_state(critical-write |s| -> { set s.total <- first; set s.log <- name; });
              }
              private fnc twice(int n): int { return n + n; }
              private fnc add(int n): int using state.write {
                return self.handle_state(critical-write |s| -> { set s.total <- s.total + n; return s.total; });
              }
              receive(ActorMail<int> mail): void using state.read, state.write {
                val int n = mail.value;
                val int now = self.add(self.twice(n));
                %s
                val String name = self.handle_state(critical-read |s| -> s.log);
                stdio.println(name + " " + to_string(mail.sequence) + " " + to_string(now));
                return;
              }
            end
            pub fnc main(): int {
              val a = spawn Counter(100, "a");
              for (let int i = 1; i < 6; set i <- i + 1) { a.send(i); }
              return 7;
            }
            """;

    @Test
    void messagesArriveInOrderAndStateStays() throws Exception {
        Result result = run(COUNTER.formatted(""));
        assertEquals(List.of("a 0 102", "a 1 106", "a 2 112", "a 3 120", "a 4 130"), result.lines());
        assertEquals(7, result.status());
        assertEquals("", result.errors());
    }

    /** An actor starts again from its last state, so its cleanup must not run; a function has nobody who repairs it. */
    @Test
    void panicSkipsFinallyInsideAnActorOnly() throws Exception {
        Result result = run("""
                define actor Work as
                  private fnc risky(int n): int {
                    if n eq 2 { panic! new Error("two"); }
                    if n eq 3 { throw! new Error("three"); }
                    return n;
                  }
                  receive(ActorMail<int> mail): void {
                    try { stdio.println("got " + to_string(self.risky(mail.value))); }
                    catch (e) { stdio.println("caught " + e.message); }
                    finally { stdio.println("cleaned " + to_string(mail.value)); }
                  }
                end
                pub fnc main(): int {
                  val w = spawn Work();
                  for (let int i = 1; i < 5; set i <- i + 1) { w.send(i); }
                  return 0;
                }
                """);
        assertEquals(List.of("got 1", "cleaned 1", "caught three", "cleaned 3", "got 4", "cleaned 4"), result.lines());
        result = run("""
                fnc fails(): int {
                  try { panic! new Error("outside"); }
                  catch (e) { stdio.println("caught"); }
                  finally { stdio.println("cleaned"); }
                  return 5;
                }
                pub fnc main(): int { return fails(); }
                """);
        assertEquals(List.of("cleaned"), result.lines());
        assertEquals(1, result.status());
    }

    @Test
    void failedMessageIsUndoneAndTheActorGoesOn() throws Exception {
        for (String failure : List.of("throw!", "panic!")) {
            Result result = run(COUNTER.formatted("if n eq 3 do " + failure + " new Error(\"no threes\"); fi"));
            // 106 + 8: the 6 of the third message is gone, and init has not run again.
            assertEquals(List.of("a 0 102", "a 1 106", "a 3 114", "a 4 124"), result.lines(), failure);
            assertEquals("actor Counter restarted after a failure: no threes\n", result.errors());
            assertEquals(7, result.status());
        }
    }

    @Test
    void textStateIsUndoneToo() throws Exception {
        Result result = run("""
                define actor Log as
                  state { let String text = ""; }
                  receive(ActorMail<String> mail): void using state.read, state.write {
                    val String more = mail.value;
                    self.handle_state(critical-write |s| -> { set s.text <- s.text + more; });
                    if more eq "bad" do throw! new Error("refused"); fi
                    stdio.println(self.handle_state(critical-read |s| -> s.text));
                  }
                end
                pub fnc main(): int {
                  val log = spawn Log();
                  log.send("ab"); log.send("bad"); log.send("cdé"); log.send("");
                  return 0;
                }
                """);
        assertEquals(List.of("ab", "abcdé", "abcdé"), result.lines());
    }

    @Test
    void actorsStartActorsAndSendToReferences() throws Exception {
        Result result = run("""
                define actor Sink as
                  state { let int seen = 0; }
                  receive(ActorMail<int> mail): void using state.write {
                    val int n = mail.value;
                    val int seen = self.handle_state(critical-write |s| -> { set s.seen <- s.seen + n; return s.seen; });
                    if seen eq 60 do stdio.println("all"); fi
                  }
                end
                define serial actor Source as
                  receive(ActorMail<bool> mail): void {
                    val sink = spawn Sink();
                    if mail.value do self.pass_on(sink, 3); fi
                  }
                  private fnc pass_on(ActorRef<Sink> sink, int rounds): void {
                    for (let int i = 0; i < rounds; set i <- i + 1) { sink.send(20); }
                  }
                end
                pub fnc main(): void {
                  val source = spawn Source();
                  source.send(false);
                  source.send(true);
                }
                """);
        assertEquals(List.of("all"), result.lines());
        assertEquals(0, result.status());
    }

    @Test
    void failureOfMainIsReported() throws Exception {
        Result result = run("""
                define actor Quiet as
                  receive(ActorMail<int> mail): void { return; }
                end
                pub fnc main(): int {
                  spawn Quiet();
                  if 1 < 2 do throw! new Error("stop here"); fi
                  return 0;
                }
                """);
        assertEquals(1, result.status());
        assertEquals("main failed: stop here\n", result.errors());
    }

    @Test
    void actorThatKeepsFailingEndsTheProgramWithAnError() throws Exception {
        Result result = run("""
                define actor Broken as
                  receive(ActorMail<int> mail): void { panic! new Error("always"); }
                end
                pub fnc main(): int {
                  val broken = spawn Broken();
                  for (let int i = 0; i < 20; set i <- i + 1) { broken.send(i); }
                  return 0;
                }
                """);
        assertEquals(2, result.status());
        assertTrue(result.errors().contains("actor Broken ended after a failure: always"), result.errors());
    }

    /** A serial actor finishes one message before the next; an ordinary one goes on with others while it waits. */
    @Test
    void waitingReceivesOverlapOnlyInOrdinaryActors() throws Exception {
        String program = """
                define actor Worker as
                  state { let int total = 0; }
                  susp receive(ActorMail<int> mail): void using state.write {
                    val int n = mail.value;
                    stdio.println("start " + to_string(n));
                    await process.sleep_async(n);
                    val int d = self.handle_state(critical-write |s| -> { set s.total <- s.total + 1; return s.total; });
                    stdio.println("end " + to_string(n) + " done " + to_string(d));
                    return;
                  }
                end
                pub fnc main(): int {
                  val w = spawn Worker();
                  w.send(300); w.send(150); w.send(20);
                  return 0;
                }
                """;
        assertEquals(List.of("start 300", "start 150", "start 20", "end 20 done 1", "end 150 done 2", "end 300 done 3"),
                run(program).lines());
        assertEquals(List.of("start 300", "end 300 done 1", "start 150", "end 150 done 2", "start 20", "end 20 done 3"),
                run(program.replace("define actor", "define serial actor")).lines());
    }

    /** What was written before an await stays when the message fails later, whether or not the await paused. */
    @Test
    void everyAwaitEndsAStep() throws Exception {
        Result result = run("""
                define actor Peer as
                  receive(ActorMail<int> mail): void { return; }
                end
                define serial actor Bank as
                  state { let int a = 100; let int test = 0; }
                  init(int which): void using state.write { self.handle_state(critical-write |s| -> { set s.test <- which; }); }
                  susp fnc quick(int n): int { return n + 1; }
                  susp fnc refuse(int n): int { if n > 0 { throw! new Error("refused"); } return n; }
                  susp fnc later(bool wait): int using state.write {
                    if wait { await sleep(1ms); }
                    self.handle_state(critical-write |s| -> { set s.a <- s.a - 1; });
                    return 1;
                  }
                  susp fnc breaks(int n): int using state.write {
                    await sleep(1ms);
                    self.handle_state(critical-write |s| -> { set s.a <- s.a - 50; });
                    if n eq 1 { panic! new Error("inside the helper"); }
                    return 1;
                  }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int kind = mail.value;
                    if kind eq 0 {
                      val int test = self.handle_state(critical-read |s| -> s.test);
                      stdio.println(to_string(test) + ": " + to_string(self.handle_state(critical-read |s| -> s.a)));
                      return;
                    }
                    val p = spawn Peer();
                    if kind eq 1 {
                      self.handle_state(critical-write |s| -> { set s.a <- s.a - 1; });
                      await p.get_ready();
                    }
                    if kind eq 2 {
                      self.handle_state(critical-write |s| -> { set s.a <- s.a - 1; });
                      val int n = await self.quick(1);
                    }
                    if kind eq 3 { val int n = await self.later(false); }
                    if kind eq 4 { val int n = await self.later(true); }
                    if kind eq 5 {
                      self.handle_state(critical-write |s| -> { set s.a <- s.a - 1; });
                      val int n = await self.refuse(1);
                    }
                    if kind eq 6 { val int n = await self.breaks(1); }
                    if kind eq 7 {
                      self.handle_state(critical-write |s| -> { set s.a <- s.a - 50; });
                      stdio.println("printing is not an await");
                    }
                    if kind > 0 { panic! new Error("after the await"); }
                  }
                end
                pub susp fnc main(): int {
                  for (let int kind = 1; kind < 8; set kind <- kind + 1) {
                    val b = await spawn Bank(kind);
                    b.send(kind); b.send(0);
                  }
                  return 0;
                }
                """);
        var lines = new java.util.ArrayList<>(result.lines());
        java.util.Collections.sort(lines);
        assertEquals(List.of("1: 99", "2: 99", "3: 99", "4: 99", "5: 99", "6: 100", "7: 100", "printing is not an await"), lines);
    }

    @Test
    void overlappingReceivesKeepTheirLocals() throws Exception {
        Result result = run("""
                // Overlapping receives keep their own locals across awaits.
                define actor Many as
                  state { let int total = 0; }
                  susp fnc inner(int n): int { let int a = n * 2; await sleep(5ms); set a <- a + n; return a; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value; let String t = "m" + to_string(n); let int sum = 0;
                    for (let int i = 0; i < 5; set i <- i + 1) { await sleep(3ms); val int got = await self.inner(n); set sum <- sum + got; }
                    if sum neq n * 15 { stdio.println("bad"); }
                    if t neq "m" + to_string(n) { stdio.println("bad text"); }
                    self.handle_state(critical-write |s| -> { set s.total <- s.total + 1; });
                    val int total = self.handle_state(critical-read |s| -> s.total);
                    if total eq 200 { stdio.println("all kept their locals"); }
                  }
                end
                pub susp fnc main(): int {
                  val m = await spawn Many();
                  for (let int i = 0; i < 200; set i <- i + 1) { m.send(i); }
                  return 0;
                }
                """);
        assertEquals(List.of("all kept their locals"), result.lines());
    }

    @Test
    void functionsWaitInBranchesLoopsAndRecursion() throws Exception {
        Result result = run("""
                susp fnc one(int n): int { await sleep(1ms); return n; }
                susp fnc nothing(): void { rt cooperate(); }
                susp fnc pick(int n): String {
                  if n eq 0 { await nothing(); return "zero"; } else if n eq 1 { return "one"; } else { val int m = await one(n); return "many " + to_string(m); }
                }
                susp fnc count(int limit): int {
                  let int sum = 0;
                  loop {
                    val int got = await one(sum + 1);
                    set sum <- got;
                    if sum eq 3 { continue; }
                    if sum >= limit { break; }
                    for (let int i = 0; i < 2; set i <- i + 1) { if i eq 1 { break; } }
                  }
                  for (let int i = 0; i < 10; set i <- i + 1) {
                    if i eq 2 { continue; }
                    if i eq 5 { break; }
                    set sum <- await one(sum + 10);
                  }
                  return sum;
                }
                susp fnc deep(int n): int { if n eq 0 { await sleep(1ms); return 0; } val int below = await deep(n - 1); return below + 1; }
                pub susp fnc main(): int {
                  val String a = await pick(0); val String b = await pick(1); val String c = await pick(7);
                  stdio.println(a + ", " + b + ", " + c);
                  val int n = await count(6); stdio.println(to_string(n));
                  val int d = await deep(1000); stdio.println(to_string(d));
                  if d eq 1000 { return await one(4); }
                  return 0;
                }
                """);
        assertEquals(List.of("zero, one, many 7", "46", "1000"), result.lines());
        assertEquals(4, result.status());
    }

    /** 10 of the failed message stay, its last 100 do not, and on_start adds 1 again. */
    @Test
    void failureAfterAWaitRestartsTheActor() throws Exception {
        Result result = run("""
                define actor Worker as
                  state { let int base = 7; }
                  on_start(): void using state.write {
                    self.handle_state(critical-write |s| -> { set s.base <- s.base + 1; });
                    stdio.println("ready");
                  }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    self.handle_state(critical-write |s| -> { set s.base <- s.base + 10; });
                    await sleep(1ms);
                    self.handle_state(critical-write |s| -> { set s.base <- s.base + 100; });
                    if mail.value eq 1 do throw! new Error("after the wait"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.base)));
                  }
                end
                pub susp fnc main(): int {
                  val w = await spawn Worker();
                  w.send(1);
                  await sleep(50ms);
                  w.send(2);
                  stop! w;
                  await w.get_done();
                  stdio.println("main ends");
                  return 0;
                }
                """);
        assertEquals(List.of("ready", "ready", "129", "main ends"), result.lines());
        assertEquals("actor Worker restarted after a failure: after the wait\n", result.errors());
    }

    @Test
    void failureOfACalledFunctionReachesMain() throws Exception {
        Result result = run("""
                susp fnc fails(int n): int { await sleep(1ms); if n eq 1 { throw! new Error("late"); } return n; }
                define actor Slow as
                  state { let int seen = 0; }
                  susp receive(ActorMail<int> mail): void using state.write {
                    await sleep(5ms);
                    self.handle_state(critical-write |s| -> { set s.seen <- s.seen + 1; });
                  }
                end
                pub susp fnc main(): int {
                  val s = spawn Slow();
                  for (let int i = 0; i < 3; set i <- i + 1) { s.send(i); }
                  val int n = await fails(1);
                  return n;
                }
                """);
        assertEquals(1, result.status());
        assertEquals("main failed: late\n", result.errors());
    }

    /** There is no time limit, and an actor can still start others then. */
    @Test
    void actorsFinishTheirWorkAfterMain() throws Exception {
        Result result = run("""
                define actor Last as
                  receive(ActorMail<int> mail): void { stdio.println("last " + to_string(mail.value)); }
                end
                define actor Slow as
                  susp receive(ActorMail<int> mail): void {
                    await sleep(5500ms);
                    val last = spawn Last();
                    last.send(mail.value);
                  }
                end
                pub fnc main(): int {
                  val slow = spawn Slow();
                  slow.send(4);
                  return 3;
                }
                """);
        assertEquals(List.of("last 4"), result.lines());
        assertEquals("", result.errors());
        assertEquals(3, result.status());
    }

    @Test
    void unchangedActorKeepsItsIdentityWhenTheProgramChanges() throws Exception {
        Path first = Files.writeString(root.resolve("first.atto"), COUNTER.formatted(""));
        Path second = Files.writeString(root.resolve("second.atto"), COUNTER.formatted("").replace("return 7;", "return 8;"));
        var a = ActorProgramAotCompiler.compile(first, Map.of(), root.resolve("first")).javaSources().keySet();
        var b = ActorProgramAotCompiler.compile(second, Map.of(), root.resolve("second")).javaSources().keySet();
        var common = new java.util.HashSet<>(a);
        common.retainAll(b);
        assertEquals(1, common.size());
        assertTrue(common.iterator().next().contains(".Actor_"));
    }

    @Test
    void programsOutsideTheSupportedPartAreRefused() throws Exception {
        String main = "\npub fnc main(): int { val a = spawn A(); return 0; }\n";
        refused("define actor A as\n  receive(ActorMail<Array<int>> mail): void { return; }\nend" + main,
                "actor messages are int, bool or String");
        refused("define actor A as\n  receive(ActorMail<int> mail): void { return; }\n  tear_down(): void { return; }\nend" + main,
                "tear_down of A");
        refused("define actor A as\n  receive(ActorMail<int> mail): void { return; }\n  susp on_start(): void { await sleep(1ms); }\nend" + main,
                "must be synchronous");
        refused("susp fnc one(): int { return 1; }\npub susp fnc main(): int { return 1 + await one(); }\n", "waiting inside ReturnStmt");
        refused("pub fnc main(): int { val a = spawn Missing(); return 0; }\n", "Missing");
    }
}
