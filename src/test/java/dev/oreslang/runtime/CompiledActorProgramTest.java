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

    private record Result(int status, String stdout, String errors) {
        List<String> lines() { return stdout.lines().toList(); }
    }

    private static final String RETURNED_TASK = """
            define class Item as
              pub let int x;
            end
            susp fnc later(rebind Item item): int { await process.sleep_async(5); return item.x; }
            fnc start(): Future<int> {
              let mut Item a = new Item(42);
              return task { return later(take! a); };
            }
            pub susp fnc main(): int {
              val int n = await start();
              return n;
            }
            """;

    @Test
    void taskOwnsTheItemWhenItsCreatorReturns() throws Exception {
        assertEquals(42, run(RETURNED_TASK).status());
        assertEquals(31, run(RETURNED_TASK.replace("Item(42)", "Item(31)").replace("task {", "task<int> {")).status());
        refused(RETURNED_TASK.replace("return task { return later(take! a); };",
                "val Future<int> f = task<int> { return later(take! a); }; val stale = a.x; return f;"), "E_MOVED");
        refused(RETURNED_TASK.replace("later(take! a)", "later(borrow! a)"), "E_OWNERSHIP");
    }

    @Test
    void implicitReceiverKeepsItsLexicalTargetBesideAnAwaitedTask() throws Exception {
        Result result = run("""
                susp fnc finish(int n): int { await process.sleep_async(1); return n + 1; }
                fnc launch(int n): Future<int> { return task { return finish(n); }; }
                fnc offset(int n): int { return 999; }
                define class Meter as
                  offset(int n): int { return n + 2; }
                  pub read_offset(int n): int { return offset(n); }
                end
                pub susp fnc main(): int {
                  val meter = new Meter();
                  val int n = meter.read_offset(39);
                  val int answer = await launch(n);
                  return answer;
                }
                """);
        assertEquals(42, result.status(), result::errors);
    }

    @Test
    void aSerialReceiveCanWaitForItsOwnScheduledChild() throws Exception {
        Files.writeString(root.resolve("math.atto"), """
                define pub module math as
                  susp fnc calculate(int n): int { await process.sleep_async(1); return n + 3; }
                  pub fnc launch(int n): Future<int> { return task { return calculate(n); }; }
                end
                """);
        Result result = run("""
                import module math from "./math.atto";
                define serial actor Worker as
                  susp receive(ActorMail<int> mail): void {
                    val int n = await math.launch(mail.value);
                    stdio.println(to_string(n));
                    return;
                  }
                end
                pub fnc main(): int {
                  val w = spawn Worker();
                  w.send(15); w.send(21);
                  return 0;
                }
                """);
        assertEquals(0, result.status(), result::errors);
        assertEquals(List.of("18", "24"), result.lines());
    }

    @Test
    void aGuardReadsTheValueOfTheMail() throws Exception {
        String program = """
                define actor Sum as
                  state { let int total = 0; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    self.handle_state(critical-write |s| -> { set s.total <- s.total + mail.value + mail.value; });
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.total - mail.value)));
                  }
                end
                pub susp fnc main(): int {
                  val sum = spawn Sum(); sum.send(3); sum.send(4);
                  stop! sum; await sum.get_done();
                  return 0;
                }
                """;
        Result result = run(program);
        assertEquals(0, result.status(), result::errors);
        assertEquals(List.of("3", "10"), result.lines());
    }

    @Test
    void returnedTaskPropagatesChildFailureAfterSuspending() throws Exception {
        String source = RETURNED_TASK.replace("return item.x;", "throw! new Error(\"child failure\");");
        Result result = run(source);
        assertEquals(1, result.status());
        assertTrue(result.errors().contains("child failure"), result::errors);
    }

    @Test
    void scalarEntryPreservesTheFullReturnValueAndRefusesANestedBlockingHost() throws Exception {
        long answer = CompiledActorGuest.runScalar(host -> new CompiledFrame() {
            @Override protected Object turn(Object in) {
                assertNotNull(OresScheduler.current());
                assertThrows(IllegalStateException.class,
                        () -> CompiledActorGuest.runScalar(unused -> CompiledFrame.of(() -> 0L)));
                return 1L << 40;
            }
        });
        assertEquals(1L << 40, answer);
    }

    @Test
    void scalarEntryPropagatesTheOriginalChildFailure() {
        var error = new IllegalArgumentException("child failed");
        var failure = assertThrows(IllegalArgumentException.class,
                () -> CompiledActorGuest.runScalar(host -> new CompiledFrame() {
                    @Override protected Object turn(Object in) {
                        return awaitTask(host.startTask(CompiledFrame.of(() -> { throw error; })));
                    }
                }));
        assertSame(error, failure);
    }

    @Test
    void interruptedHostDrainsTheScheduledChildBeforeClosingTheVm() {
        var caller = Thread.currentThread();
        var cleaned = new java.util.concurrent.atomic.AtomicBoolean();
        var handle = new java.util.concurrent.atomic.AtomicReference<TaskHandle<Object>>();
        assertThrows(InterruptedException.class, () -> CompiledActorGuest.runScalar(host -> new CompiledFrame() {
            @Override protected Object turn(Object in) {
                var root = OresScheduler.requireCurrent();
                handle.set(host.startTask(new CompiledFrame() {
                    @Override protected Object turn(Object ignored) {
                        assertSame(root, OresScheduler.requireCurrent());
                        if (pc++ == 0) {
                            caller.interrupt();
                            return suspend(host.sleep(60000));
                        }
                        cleaned.set(true);
                        return null;
                    }
                    @Override protected Object failed(Throwable failure) {
                        assertTrue(OresScheduler.cancellationCleanupTurn());
                        return suspend(host.sleep(1));
                    }
                }));
                return awaitTask(handle.get());
            }
        }));
        assertTrue(cleaned.get());
        assertTrue(handle.get().getDone().isDone());
    }

    @Test
    void cancelledCallerWaitsForItsChildAndLeavesASiblingRunning() throws Exception {
        var started = new OresFuture<Void>();
        var release = new OresFuture<Void>();
        var cleaned = new java.util.concurrent.atomic.AtomicBoolean();
        var child = new java.util.concurrent.atomic.AtomicReference<TaskHandle<Object>>();
        int status = CompiledActorGuest.run(new String[0], List.of(), host -> new CompiledFrame() {
            TaskHandle<Object> owner, sibling;

            @Override protected Object turn(Object in) {
                switch (pc++) {
                    case 0 -> {
                        OresScheduler pool = OresScheduler.requireCurrent();
                        sibling = host.startTask(new CompiledFrame() {
                            @Override protected Object turn(Object ignored) {
                                return pc++ == 0 ? await(release) : 29L;
                            }
                        });
                        owner = host.startTask(new CompiledFrame() {
                            @Override protected Object turn(Object ignored) {
                                child.set(host.startTask(new CompiledFrame() {
                                    @Override protected Object turn(Object ignored) {
                                        assertSame(pool, OresScheduler.requireCurrent());
                                        if (pc++ == 0) {
                                            started.completeFromRuntime(null);
                                            return suspend(host.sleep(60000));
                                        }
                                        cleaned.set(true);
                                        return null;
                                    }
                                    @Override protected Object failed(Throwable failure) {
                                        assertTrue(OresScheduler.cancellationCleanupTurn());
                                        return suspend(host.sleep(1));
                                    }
                                }));
                                return awaitTask(child.get());
                            }
                        });
                        return await(started);
                    }
                    case 1 -> {
                        assertTrue(owner.cancel());
                        return await(owner.getDone());
                    }
                    case 2 -> {
                        assertInstanceOf(TaskHandle.Cancelled.class, in);
                        assertTrue(cleaned.get());
                        assertTrue(child.get().getDone().isDone());
                        assertFalse(child.get().cancel());
                        assertFalse(sibling.isCancellationRequested());
                        release.completeFromRuntime(null);
                        return await(sibling.getDone());
                    }
                    default -> { return ((TaskHandle.Success<?>) in).value(); }
                }
            }
        }, "");
        assertEquals(29, status);
    }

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
            }, "", new PrintStream(out, false, StandardCharsets.UTF_8), new PrintStream(err, false, StandardCharsets.UTF_8));
            return new Result(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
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


    private static final String SUPERVISED = """
            define actor Step as
              receive(ActorMail<int> mail): void {
                self.send(mail.value + 9);
                self.end();
                return;
              }
            end
            pub async routine main(): void {
              val first = spawn Step() under workers;
              await first.get_ready();
              val second = spawn Step() with { supervisor = workers; resources { mailbox_capacity = 1; } };
              await second.get_ready();
              first.send(28);
              val mid = (await first.outputs.next()).value.unwrap();
              second.send(mid.value);
              val result = (await second.outputs.next()).value.unwrap();
              stdio.stdout.write(result.value);
              await first.get_done();
              await second.get_done();
              val closed = await first.outputs.next();
              stdio.stdout.write(closed.done);
              stdio.stdout.write(closed.value.is_none());
              return;
            }
            """;

    @Test
    void workerStreamsResumeTheMainFrameAndCloseWithoutInventingAValue() throws Exception {
        for (String kind : List.of("define actor", "define serial actor")) {
            Result result = run(SUPERVISED.replace("define actor", kind));
            assertEquals(0, result.status(), result.errors());
            assertEquals("46truetrue", result.stdout());
            assertEquals("", result.errors());
        }
    }

    @Test
    void supervisedSpawnRetainsTheVmMailboxCeiling() throws Exception {
        Result result = run(SUPERVISED.replace("mailbox_capacity = 1", "mailbox_capacity = 8193"));
        assertEquals(1, result.status());
        assertTrue(result.errors().contains("E_SPAWN_QUOTA"), result.errors());
        assertEquals("", result.stdout());
    }

    @Test
    void checkedWorkerStartupAndStateSurviveRepeatedOutputWaits() throws Exception {
        Result result = run("""
                define serial actor Accumulate as
                  state { let int count = 0; }
                  private init(int seed): void using state.write {
                    self.handle_state(critical-write |s| -> { set s.count <- seed; });
                  }
                  receive(ActorMail<int> mail): void using state.write {
                    val int add = mail.value;
                    val int n = self.handle_state(critical-write |s| -> { set s.count <- s.count + add; return s.count; });
                    self.send(n);
                    return;
                  }
                end
                pub async routine main(): void {
                  val worker = spawn Accumulate(3) under workers;
                  await worker.get_ready();
                  worker.send(4);
                  val first = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(first.value);
                  worker.send(35);
                  val second = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(second.value);
                  stop! worker;
                  await worker.get_done();
                  return;
                }
                """);
        assertEquals(0, result.status(), result.errors());
        assertEquals("742", result.stdout());
        assertEquals("", result.errors());
    }

    @Test
    void producerWithAnOutputTypeOutsideTheCompiledAbiIsRefusedBeforeEmission() throws Exception {
        refused("""
                define actor Mismatch as
                  receive(ActorMail<int> mail): void { self.send(true); return; }
                end
                pub fnc main(): int { val worker = spawn Mismatch() under workers; return 0; }
                """, "static type mismatch INT/BOOL");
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

    /** The interpreter prints the same lines, here and in the next three tests. */
    @Test
    void functionsWaitInsideTry() throws Exception {
        Result result = run("""
                susp fnc fails(int n): int { await sleep(1ms); if n eq 1 { throw! new Error("late"); } return n; }
                susp fnc around(int n): int {
                  let int out = 0;
                  try {
                    stdio.println("before " + to_string(n));
                    val int v = await fails(n);
                    set out <- v + 10;
                    if n eq 2 { throw! new Error("direct"); }
                  } catch (e) {
                    stdio.println("caught " + e.message);
                    await sleep(1ms);
                    set out <- out + 100;
                  } finally {
                    stdio.println("clean 1");
                    await sleep(1ms);
                    stdio.println("clean 2");
                  }
                  stdio.println("after " + to_string(out));
                  return out;
                }
                susp fnc early(int n): int {
                  for (let int i = 0; i < 5; set i <- i + 1) {
                    try {
                      try {
                        await sleep(1ms);
                        if i eq 1 { continue; }
                        if i eq n { break; }
                        if i eq 3 { return i * 100; }
                        stdio.println("body " + to_string(i));
                      } finally { await sleep(1ms); stdio.println("inner " + to_string(i)); }
                    } finally { stdio.println("outer " + to_string(i)); }
                  }
                  return 0 - 1;
                }
                susp fnc through(): int {
                  try { val int v = await fails(1); return v; }
                  finally { stdio.println("through"); }
                }
                susp fnc rethrown(): int {
                  try { val int v = await through(); return v; }
                  catch (e) { stdio.println("outside " + e.message); throw! new Error("second"); }
                  finally { await sleep(1ms); stdio.println("last"); }
                }
                susp fnc replaced(): int {
                  try { val int v = await fails(1); return v; }
                  finally { await sleep(1ms); throw! new Error("from cleanup"); }
                }
                pub susp fnc main(): int {
                  val int a = await around(0);
                  val int b = await around(1);
                  val int c = await around(2);
                  val int d = await early(2);
                  val int e = await early(9);
                  stdio.println(to_string(a) + " " + to_string(b) + " " + to_string(c) + " " + to_string(d) + " " + to_string(e));
                  try { val int f = await rethrown(); stdio.println(to_string(f)); } catch (x) { stdio.println("main " + x.message); }
                  return 3;
                }
                """);
        assertEquals(List.of("before 0", "clean 1", "clean 2", "after 10", "before 1", "caught late", "clean 1", "clean 2",
                "after 100", "before 2", "caught direct", "clean 1", "clean 2", "after 112", "body 0",
                "inner 0", "outer 0", "inner 1", "outer 1", "inner 2", "outer 2", "body 0", "inner 0",
                "outer 0", "inner 1", "outer 1", "body 2", "inner 2", "outer 2", "inner 3", "outer 3",
                "10 100 112 -1 300", "through", "outside late", "last", "main second"), result.lines());
        assertEquals(3, result.status());
    }

    /** Arms and loop bodies that wait, and leave early. */
    @Test
    void functionsWaitInsideMatchAndForOf() throws Exception {
        Result result = run("""
                susp fnc word(int n): String { await sleep(1ms); return "w" + to_string(n); }
                susp fnc maybe(int n): Option<int> { await sleep(1ms); if n eq 2 { return None; } return Some(n); }
                susp fnc pick(int n): int {
                  do match first n over
                    on 0 -> { await sleep(1ms); stdio.println("zero"); }
                    on 1 -> { return 11; }
                    on k when k > 5 -> { val String w = await word(k); stdio.println("big " + w); return k; }
                    on _ -> { await sleep(1ms); stdio.println("other"); }
                  end
                  return 0 - 1;
                }
                susp fnc options(): int {
                  let int sum = 0;
                  for (let int i = 0; i < 5; set i <- i + 1) {
                    do match await maybe(i) over
                      on Some(v) -> { if v eq 1 { continue; } await sleep(1ms); set sum <- sum + v; }
                      on None -> { stdio.println("none at " + to_string(i)); await sleep(1ms); }
                    end
                  }
                  return sum;
                }
                susp fnc each(): int {
                  const names = Array.of("a", "b", "c", "d");
                  let int n = 0; const twos = Array.of(1, 2);
                  for (const name of names) {
                    if name eq "b" { continue; }
                    await sleep(1ms);
                    if name eq "d" { break; }
                    for (const k of twos) { await sleep(1ms); stdio.println(name + to_string(k)); set n <- n + k; }
                  }
                  return n;
                }
                pub susp fnc main(): int {
                  val int a = await pick(0);
                  val int b = await pick(1);
                  val int c = await pick(7);
                  val int d = await pick(3);
                  val int e = await options();
                  val int f = await each();
                  stdio.println(to_string(a) + " " + to_string(b) + " " + to_string(c) + " " + to_string(d) + " " + to_string(e) + " " + to_string(f));
                  return 0;
                }
                """);
        assertEquals(List.of("zero", "big w7", "other", "none at 2", "a1", "a2", "c1", "c2", "-1 11 7 -1 7 6"), result.lines());
        assertEquals(0, result.status());
    }

    /** Objects that live across a wait. */
    @Test
    void ownedObjectsStayAcrossWaitsInsideTry() throws Exception {
        Result result = run("""
                define class Box as
                  pub let int n;
                  pub init(int n): void { set self.n <- n; return; }
                end
                susp fnc check(int n): int { await sleep(1ms); if n eq 3 { throw! new Error("no box"); } return n; }
                susp fnc open(int n): int {
                  let int sum = 0;
                  try {
                    const b = new Box(n);
                    val int x = await check(n);
                    set sum <- b.n;
                    val int y = await check(3);
                    const c = new Box(y);
                    set sum <- sum + c.n;
                  } catch (e) { set sum <- sum + 1000; }
                  return sum;
                }
                susp fnc boxes(): int {
                  let int sum = 0;
                  const all = Array.of(new Box(1), new Box(2));
                  for (const b of all) { await sleep(1ms); set sum <- sum + b.n; }
                  return sum;
                }
                pub susp fnc main(): int {
                  val int a = await open(5);
                  val int b = await boxes();
                  stdio.println(to_string(a) + " " + to_string(b));
                  return 0;
                }
                """);
        assertEquals(List.of("1005 3"), result.lines());
        assertEquals(0, result.status());
    }

    /** The panic of message 3 runs no cleanup and undoes the step. */
    @Test
    void receivesWaitInsideTry() throws Exception {
        Result result = run("""
                define actor Work as
                  state { let int done_count = 0; let int failed = 0; }
                  private susp fnc risky(int n): int { await sleep(1ms); if n eq 2 { throw! new Error("no twos"); } if n eq 3 { panic! new Error("threes end it"); } return n; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    try {
                      val int v = await self.risky(n);
                      self.handle_state(critical-write |s| -> { set s.done_count <- s.done_count + v; });
                    } catch (e) {
                      stdio.println("caught " + e.message);
                      self.handle_state(critical-write |s| -> { set s.failed <- s.failed + 1; });
                    } finally {
                      await sleep(1ms);
                      val int good = self.handle_state(critical-read |s| -> s.done_count);
                      val int bad = self.handle_state(critical-read |s| -> s.failed);
                      stdio.println("cleaned " + to_string(n) + " " + to_string(good) + "/" + to_string(bad));
                    }
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Work();
                  for (let int i = 1; i < 6; set i <- i + 1) { w.send(i); await sleep(60ms); }
                  return 0;
                }
                """);
        assertEquals(List.of("cleaned 1 1/0", "caught no twos", "cleaned 2 1/1", "cleaned 4 5/1", "cleaned 5 10/1"), result.lines());
        assertEquals(0, result.status());
    }

    /** Return, break and continue out of loops, matches and blocks inside one another. */
    @Test
    void exitsRunEveryFinallyOnTheWay() throws Exception {
        Result result = run("""
                susp fnc t(String s): int { stdio.println(s); await sleep(1ms); return 1; }
                susp fnc bad(String s): int { await sleep(1ms); throw! new Error(s); }
                susp fnc walk(int stop): int {
                  const all = Array.of(1, 2, 3, 4);
                  let int round = 0;
                  while round < 3 {
                    set round <- round + 1;
                    try {
                      for (const k of all) {
                        try {
                          do match first k over
                            on 1 -> { await t("one"); continue; }
                            on 2 when stop eq 2 -> { return round * 1000 + await t("two"); }
                            on 3 when stop eq 3 -> { break; }
                            on 4 when stop eq 4 -> { val int x = await bad("four"); stdio.println(to_string(x)); }
                            on _ -> { await t("k" + to_string(k)); }
                          end
                          stdio.println("end of " + to_string(k));
                        } finally {
                          try { if k eq 3 { val int y = await bad("in cleanup"); stdio.println(to_string(y)); } }
                          catch (e) { await t("cleanup caught " + e.message); }
                          finally { stdio.println("f" + to_string(k)); }
                        }
                      }
                      if round eq 2 { break; }
                    } catch (e) {
                      await t("caught " + e.message);
                      if round eq 1 { continue; }
                      return 0 - round;
                    } finally { await t("round " + to_string(round)); }
                    stdio.println("next");
                  }
                  return round;
                }
                susp fnc value(int n): int {
                  try { if n eq 1 { return n * 10; } await t("value"); return match n over on 2 -> 20, on _ -> 30 end; }
                  finally { await t("value end"); }
                }
                susp fnc nothing(bool early): void {
                  try { if early { return; } await t("late"); } finally { await t("nothing"); }
                  stdio.println("after");
                }
                pub susp fnc main(): int {
                  val int a = await walk(2); val int b = await walk(3); val int c = await walk(4); val int d = await walk(0);
                  val int e = await value(1); val int f = await value(2); val int g = await value(3);
                  await nothing(true); await nothing(false);
                  stdio.println(to_string(a) + " " + to_string(b) + " " + to_string(c) + " " + to_string(d) + " " + to_string(e + f + g));
                  return 0;
                }
                """);
        assertEquals(List.of("one", "f1", "two", "f2", "round 1", "one", "f1", "k2", "end of 2", "f2",
                "cleanup caught in cleanup", "f3", "round 1", "next", "one", "f1", "k2", "end of 2", "f2",
                "cleanup caught in cleanup", "f3", "round 2", "one", "f1", "k2", "end of 2", "f2", "k3",
                "end of 3", "cleanup caught in cleanup", "f3", "f4", "caught four", "round 1", "one", "f1",
                "k2", "end of 2", "f2", "k3", "end of 3", "cleanup caught in cleanup", "f3", "f4",
                "caught four", "round 2", "one", "f1", "k2", "end of 2", "f2", "k3", "end of 3",
                "cleanup caught in cleanup", "f3", "k4", "end of 4", "f4", "round 1", "next", "one", "f1", "k2",
                "end of 2", "f2", "k3", "end of 3", "cleanup caught in cleanup", "f3", "k4", "end of 4", "f4",
                "round 2", "value end", "value", "value end", "value", "value end", "nothing", "late",
                "nothing", "after", "1001 2 -2 2 60"), result.lines());
        assertEquals(0, result.status());
    }

    /** What stands left of a wait runs before it. */
    @Test
    void waitsInsideExpressionsKeepTheOrder() throws Exception {
        Result result = run("""
                define class Count as
                  pub let int n;
                  pub init(int n): void { set self.n <- n; return; }
                  pub mtd next(): int { set self.n <- self.n + 1; return self.n; }
                end
                define actor Sum as
                  state { let int total = 0; }
                  private susp fnc twice(int n): int { await sleep(1ms); return n + n; }
                  susp receive(ActorMail<int> mail): void using state.write {
                    val int n = 100 + await self.twice(mail.value) * 2;
                    val int now = self.handle_state(critical-write |s| -> { set s.total <- s.total + n; return s.total; });
                    stdio.println("sum " + to_string(now + await self.twice(1)));
                  }
                end
                susp fnc say(String s, int n): int { stdio.println("say " + s); await sleep(1ms); return n; }
                susp fnc two(int a, int b): int { stdio.println("two " + to_string(a) + " " + to_string(b)); await sleep(1ms); return a - b; }
                susp fnc small(int n): bool { await sleep(1ms); return n < 3; }
                fnc add(int a, int b, int c): int { return a * 100 + b * 10 + c; }
                fnc loud(int n): int { stdio.println("loud " + to_string(n)); return n; }
                pub susp fnc main(): int {
                  val c = new Count(0);
                  val int a = add(loud(1), await say("b", 2), loud(3));
                  val int b = c.next() * 10 + await say("x", c.next());
                  let int i = 0;
                  while await small(i) do set i <- i + 1; done
                  set i <- i + await two(await say("l", 9), await say("r", 4)) - i;
                  if !await small(i) { stdio.println("big " + to_string(i)); }
                  if await small(1) && a eq 123 { stdio.println("and"); }
                  stdio.println(to_string(await say("p", a)) + "/" + to_string(b) + "/" + to_string(c.next()));
                  val s = spawn Sum();
                  s.send(await say("sent", 5)); s.send(1);
                  try { throw! new Error("e" + to_string(await say("t", 7))); } catch (e) { stdio.println(e.message); }
                  return i + await say("end", 1);
                }
                """);
        assertEquals(List.of("loud 1", "say b", "loud 3", "say x", "say l", "say r", "two 9 4", "big 5", "and", "say p",
                "123/12/3", "say sent", "say t", "e7", "say end", "sum 122", "sum 226"), result.lines());
        assertEquals(6, result.status());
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

    @Test
    void wholeNumbersDivide() throws Exception {
        assertEquals(List.of("-3 -1 2 5", "3 1", "thrown", "thrown", "thrown", "thrown"), run("""
                fnc odd(int kind, int a, int b): int {
                  if kind eq 0 { return Integer.div_trunc(a, b); }
                  if kind eq 1 { return Integer.rem(a, b); }
                  return Integer.mod(a, b);
                }
                fnc tried(int kind, int a, int b): String {
                  try { return to_string(odd(kind, a, b)); } catch (Error e) { return "thrown"; }
                }
                susp fnc later(int n): int { await sleep(1ms); return n; }
                pub susp fnc main(): int {
                  stdio.println(to_string(Integer.div_trunc(-7, 2)) + " " + to_string(Integer.rem(-7, 2)) + " "
                      + to_string(Integer.mod(-7, 3)) + " " + to_string(Integer.bit_xor(6, 3)));
                  stdio.println(to_string(Integer.div_trunc(await later(7), 2)) + " " + to_string(Integer.rem(7, await later(2))));
                  for (let int kind = 0; kind < 3; set kind <- kind + 1) { stdio.println(tried(kind, 7, 0)); }
                  stdio.println(tried(0, -9223372036854775807 - 1, -1));
                  return 0;
                }
                """).lines());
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

    /** State and the messages of a step commit together (atto-spec chapter 18, "Commit"). */
    @Test
    void messagesOfAFailedStepAreNotDelivered() throws Exception {
        Result result = run("""
                define actor Sink as
                  receive(ActorMail<int> mail): void { stdio.println("sink " + to_string(mail.value)); }
                end
                define actor Relay as
                  state { let int seen = 0; }
                  susp receive(ActorMail<int> mail): void using state.write {
                    val int n = mail.value;
                    val sink = spawn Sink();
                    self.handle_state(critical-write |s| -> { set s.seen <- n; });
                    sink.send(n * 10);
                    if n eq 2 do throw! new Error("two"); fi
                    await sleep(1ms);
                    sink.send(n * 10 + 1);
                    if n eq 3 do throw! new Error("three"); fi
                  }
                end
                pub susp fnc main(): int {
                  val r = spawn Relay();
                  for (let int i = 1; i < 4; set i <- i + 1) { r.send(i); await sleep(100ms); }
                  return 0;
                }
                """);
        assertEquals(List.of("sink 10", "sink 11", "sink 30"), result.lines());
        assertEquals("actor Relay restarted after a failure: two\nactor Relay restarted after a failure: three\n", result.errors());
        assertEquals(0, result.status());
    }

    /** main has ended, and the restart is the last thing that happens. */
    @Test
    void aRestartedActorCanSendAfterMain() throws Exception {
        Result result = run("""
                define actor Sink as
                  receive(ActorMail<int> mail): void { stdio.println("sink " + to_string(mail.value)); }
                end
                define actor Relay as
                  state { let int starts = 0; }
                  on_start(): void using state.write {
                    val int n = self.handle_state(critical-write |s| -> { set s.starts <- s.starts + 1; return s.starts; });
                    val sink = spawn Sink();
                    sink.send(n);
                  }
                  receive(ActorMail<int> mail): void { throw! new Error("always"); }
                end
                pub fnc main(): int { val r = spawn Relay(); r.send(1); return 0; }
                """);
        assertEquals(List.of("sink 1", "sink 2"), result.lines());
        assertEquals(0, result.status());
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
    void aGuardCallsFunctionsAndHasLoops() throws Exception {
        Files.writeString(root.resolve("lib.atto"), """
                define pub module helps as
                  pub fnc capped(int n, int top): int { if n > top { return top; } return n; }
                end
                """);
        Result result = run("""
                import module helps from "./lib.atto";
                define class Tally as
                  pub let int sum = 0;
                  pub add(int n): void { set self.sum <- self.sum + n; }
                end
                fnc doubled(int n): int { return n * 2; }
                fnc tag(String text, int n): String { return text + to_string(n); }
                define actor Keeper as
                  state { let int n = 4; let bool full = false; let String last = "none"; val int top = 50; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    self.handle_state(critical-write |s| -> {
                      for (let int i = 0; i < mail.value; set i <- i + 1) { set s.n <- helps.capped(s.n + doubled(i), s.top); }
                      let mut Tally tally = new Tally();
                      tally.add(s.n); tally.add(1);
                      set s.full <- s.n eq s.top;
                      set s.last <- tag("sum", tally.sum);
                    });
                    val String line = self.handle_state(critical-read |s| -> { val int twice = doubled(s.n); return tag(s.last + " ", twice); });
                    stdio.println(line + " " + to_string(self.handle_state(critical-read |s| -> s.full)));
                  }
                end
                pub fnc main(): int { val k = spawn Keeper(); k.send(3); k.send(5); k.send(9); return 0; }
                """);
        assertEquals(List.of("sum11 20 false", "sum31 60 false", "sum51 100 true"), result.lines(), result::errors);
        assertEquals(0, result.status());
    }

    @Test
    void whatAGuardWroteBeforeACaughtErrorStays() throws Exception {
        Result result = run("""
                fnc risky(int n): int { if n eq 2 { throw! new Error("no twos"); } return n; }
                define actor Keeper as
                  state { let int n = 0; }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    try { self.handle_state(critical-write |s| -> { set s.n <- s.n + 10; set s.n <- s.n + risky(mail.value); }); }
                    catch (Error e) { stdio.println("caught " + e.message); }
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.n)));
                  }
                end
                pub fnc main(): int { val k = spawn Keeper(); k.send(1); k.send(2); k.send(3); return 0; }
                """);
        assertEquals(List.of("11", "caught no twos", "21", "34"), result.lines(), result::errors);
        assertEquals(0, result.status());
    }

    @Test
    void guardsWithCallsOfReceivesThatWaitLoseNothing() throws Exception {
        Result result = run("""
                fnc next(int n): int { return n + 1; }
                define actor Keeper as
                  state { let int n = 0; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int mine = self.handle_state(critical-write |s| -> { set s.n <- next(s.n); return s.n; });
                    await sleep(3ms);
                    self.handle_state(critical-write |s| -> { set s.n <- next(s.n); });
                    if mine eq 3 { await sleep(40ms); stdio.println(to_string(self.handle_state(critical-read |s| -> next(s.n)))); }
                    return;
                  }
                end
                pub fnc main(): int { val k = spawn Keeper(); k.send(1); k.send(2); k.send(3); return 0; }
                """);
        assertEquals(List.of("7"), result.lines(), result::errors);
        assertEquals(0, result.status());
    }

    @Test
    void aFailedReceiveGivesBackWhatItsGuardWrote() throws Exception {
        Result result = run("""
                fnc risky(int n): int { if n eq 2 { panic! new Error("twos end it"); } return n; }
                define actor Keeper as
                  state { let int n = 0; }
                  on_start(): void { stdio.println("start"); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    self.handle_state(critical-write |s| -> { set s.n <- s.n + 10; set s.n <- s.n + risky(mail.value); });
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.n)));
                  }
                end
                pub fnc main(): int { val k = spawn Keeper(); k.send(1); k.send(2); k.send(3); return 0; }
                """);
        assertEquals(List.of("start", "11", "start", "24"), result.lines());
        assertTrue(result.errors().contains("actor Keeper restarted after a failure: twos end it"), result::errors);
        assertEquals(0, result.status());
    }

    @Test
    void programsOutsideTheSupportedPartAreRefused() throws Exception {
        String main = "\npub fnc main(): int { val a = spawn A(); return 0; }\n";
        refused("define actor A as\n  receive(ActorMail<Array<int>> mail): void { return; }\nend" + main,
                "actor messages are int, bool or String");
        refused("define actor A as\n  receive(ActorMail<int> mail): void { return; }\n  tear_down(): void { return; }\nend" + main,
                "tear_down of A");
        refused("define actor A as\n  receive(ActorMail<int> mail): void { return; }\n  susp on_start(): void { await sleep(1ms); }\nend" + main,
                "on_start of A, which waits");
        refused("susp fnc yes(): bool { return true; }\npub susp fnc main(): int { val bool b = true && await yes(); return 0; }\n",
                "waiting on the right of &&");
        refused("pub fnc main(): int { val a = spawn Missing(); return 0; }\n", "Missing");
        refused("define actor A as\n  state { let Array<int> seen = new Array<int>(); }\n  receive(ActorMail<int> mail): void using state.write {\n"
                + "    self.handle_state(critical-write |s| -> { s.seen.push(mail.value); });\n  }\nend" + main, "state field seen of A");
        refused("fnc later(int n): int { stdio.println(\"no\"); return n; }\ndefine actor A as\n  state { let int n = 0; }\n  receive(ActorMail<int> mail): void using state.write {\n"
                + "    self.handle_state(critical-write |s| -> { set s.n <- later(s.n); });\n  }\nend" + main, "ACTOR_STATE_GUARD");
    }
}
