package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.io.TempDir;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(20)
final class SourceLoopSoftPreemptionTest {
    @Test
    void asyncForLoopRunsThousandsOfIterationsWithoutStackGrowthOrReplay() throws Exception {
        String output = run("""
                async fnc count(): int {
                  let total = 0;
                  for (let i = 0; i < 10000; set i <- i + 1) {
                    set total <- total + 1;
                  }
                  return total;
                }

                pub async fnc main(): void {
                  stdio.stdout.write(await count());
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  return;
                }
                """);
        assertTrue(output.startsWith("10000|"), output);
        long cooperates = Long.parseLong(output.substring("10000|".length()));
        assertTrue(cooperates > 0, "CPU-only source loops must release their carrier at least once");
    }

    @Test
    void nestedIfAndLoopPreserveContinueBreakAndMutableLocals() throws Exception {
        assertEquals("667", run("""
                async fnc count(): int {
                  let count = 0;
                  let i = 0;
                  if true; do
                    loop do
                      set i <- i + 1;
                      if Integer.rem(i, 3) == 0; do
                        continue;
                      fi
                      set count <- count + 1;
                      if i == 1000; do
                        break;
                      fi
                    done
                  fi
                  return count;
                }

                pub async fnc main(): void {
                  stdio.stdout.write(await count());
                  return;
                }
                """));
    }

    /** A task may hand over its carrier in a loop while it holds rows or objects that it lent to itself. */
    @Test
    void borrowsStayValidWhenALoopHandsOver() throws Exception {
        String output = run("""
                define inverted class Row as pub let int a; pub let String name; end
                define class Plain as pub let int a; constructor(int a) { self.a = a; } end

                susp fnc sum(Array<Plain> xs): int {
                  let int s = 0;
                  for (const x of xs) { for (let int i = 0; i < 100; i++) { set s <- s + x.a; } }
                  return s;
                }

                susp fnc work(int base): int {
                  const mut rows = new InvertedArray<Row>();
                  for (let int i = 0; i < 300; i++) { rows.push(base, "r"); }
                  for (borrow! mut r of rows) { r.a = r.a + 1; }
                  let int s = 0;
                  for (const r of rows) { for (let int i = 0; i < 20; i++) { set s <- s + r.a; } }
                  if (s > 0) {
                    const first = borrow! rows[0];
                    for (let int i = 0; i < 2000; i++) { set s <- s + first.a; }
                  }
                  const mut xs = new Array<Plain>();
                  for (let int i = 0; i < 30; i++) { xs.add(new Plain(base)); }
                  return s + await sum(xs);
                }

                pub susp fnc main(): void {
                  val one = task { return await work(1); };
                  val two = task { return await work(10); };
                  const int a = await one;
                  const int b = await two;
                  stdio.stdout.write(a);
                  stdio.stdout.write("|");
                  stdio.stdout.write(b);
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  return;
                }
                """);
        // 300 rows * 20 * (base + 1), 2000 * (base + 1), 30 objects * 100 * base
        assertTrue(output.startsWith("19000|118000|"), output);
        assertTrue(Long.parseLong(output.substring("19000|118000|".length())) > 0, output);
    }

    @Test
    void nestedForOfDoesNotRepeatConsumedIteratorElementsAfterCooperate() throws Exception {
        assertEquals("2400", run("""
                async fnc count(): int {
                  let total = 0;
                  for (let i = 0; i < 600; set i <- i + 1) do
                    for const item of arr[1, 2, 3, 4] do
                      set total <- total + 1;
                    done
                  done
                  return total;
                }

                pub async fnc main(): void {
                  stdio.stdout.write(await count());
                  return;
                }
                """));
    }

    @Test
    void synchronousReceiveLoopAutoPreemptsWithoutOvertakingLaterMailboxMessages()
            throws Exception {
        String output = run("""
                define serial actor Worker as
                  state { let int count; }

                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.count = 0; });
                    return;
                  }

                  receive(ActorMail<String> mail): void {
                    if mail.value == "first"; do
                      for (let i = 0; i < 4000; set i <- i + 1) do
                        self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                      done
                      self.send(self.handle_state(critical-read |s| -> s.count));
                      return;
                    fi
                    if mail.value == "second"; do
                      self.send(self.handle_state(critical-read |s| -> s.count) + 1);
                      self.end();
                    fi
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send("first");
                  worker.send("second");
                  val first = (await worker.outputs.next()).value.unwrap();
                  val second = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(first.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(second.value);
                  await worker.get_done();
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  return;
                }
                """);
        assertTrue(output.startsWith("4000|4001|"), output);
        long cooperates = Long.parseLong(output.substring("4000|4001|".length()));
        assertTrue(cooperates > 0, "synchronous actor receive must be source-task preemptible");
    }

    @Test
    void automaticLoopCooperationDoesNotYieldWhileMutexGuardIsLive() throws Exception {
        assertEquals("2000|0", run("""
                define class Counter as
                  pub let int value = 0;
                end
                pub async routine main(): void {
                  val mutex = Mutex.new(new Counter());
                  val lock_guard = mutex.lock();
                  for (let i = 0; i < 2000; set i <- i + 1) do
                    lock_guard.value = lock_guard.value + 1;
                  done
                  stdio.stdout.write(lock_guard.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  lock_guard.release();
                  return;
                }
                """));
    }

    @Test
    void blockingChannelAndSelectCannotArmUnderLiveMutexGuard() {
        // These must fail promptly instead of creating pending channel
        // waiters or consuming a message while a no-yield guard is live.
        for (String operation : new String[] {
                "readch pipe;",
                "writech pipe, 7;",
                "select { case readch pipe: val item { } }"
        }) {
            RuntimeException rejected = assertThrows(RuntimeException.class,
                    () -> run("""
                            define class Counter as
                              pub let int value = 0;
                            end
                            pub async routine main(): void {
                              val mutex = Mutex.new(new Counter());
                              val Channel<int> pipe = Channel.new<int>(0);
                              val lock_guard = mutex.lock();
                            """ + operation + """
                              lock_guard.release();
                              return;
                            }
                            """), operation);
            assertTrue(rejected.getMessage().contains("MutexGuard"),
                    operation + ": " + rejected.getMessage());
        }
    }

    @Test
    void pendingActorCompletionCannotParkWhileHoldingLiveMutexGuard() {
        RuntimeException failure = assertThrows(RuntimeException.class, () -> run("""
                define class Counter as
                  pub let int value = 0;
                end
                define actor Idle as
                  receive(ActorMail<String> mail): void {
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val idle = spawn Idle();
                  await idle.get_ready();
                  val pending = idle.get_done();
                  val mutex = Mutex.new(new Counter());
                  val lock_guard = mutex.lock();
                  await pending;
                  lock_guard.release();
                  return;
                }
                """));
        assertTrue(failure.getMessage().contains("MutexGuard"),
                "a pending Future must not park with the lock held: " + failure.getMessage());
    }

    @Test
    void settledActorCompletionIsAlsoRejectedByStaticNoYieldChecking() {
        // Source ownership checking forbids await under a guard even when the
        // Future is known to be settled at runtime. The runtime inline path
        // remains relevant to host calls that have escaped source admission.
        RuntimeException failure = assertThrows(RuntimeException.class, () -> run("""
                define class Counter as
                  pub let int value = 0;
                end
                define actor Idle as
                  receive(ActorMail<String> mail): void {
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val idle = spawn Idle();
                  await idle.get_ready();
                  idle.send("stop");
                  await idle.get_done();
                  val mutex = Mutex.new(new Counter());
                  val lock_guard = mutex.lock();
                  await idle.get_done();
                  lock_guard.release();
                  stdio.stdout.write("unreachable");
                  return;
                }
                """));
        assertTrue(failure.getMessage().contains("MutexGuard"),
                "static no-yield admission must reject even a settled await: "
                        + failure.getMessage());
    }

    @Test
    void blockingChannelReadWriteRemainUsableAfterReleasingMutex()
            throws Exception {
        assertEquals("7", run("""
                define class Counter as
                  pub let int value = 0;
                end
                pub async routine main(): void {
                  val mutex = Mutex.new(new Counter());
                  val Channel<int> pipe = Channel.new<int>(1);
                  val lock_guard = mutex.lock();
                  lock_guard.value = 7;
                  lock_guard.release();
                  writech pipe, 7;
                  stdio.stdout.write(readch pipe);
                  return;
                }
                """));
    }

    @Test
    void generatorCannotUseCooperateToEscapeALiveMutexGuard() {
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> run("""
                        define class Counter as
                          pub let int value = 0;
                        end
                        generator fnc bad(): int {
                          val mutex = Mutex.new(new Counter());
                          val lock_guard = mutex.lock();
                          rt cooperate;
                          lock_guard.release();
                          yield 7;
                          return;
                        }
                        pub routine main(): void {
                          return;
                        }
                        """));
        assertTrue(failure.getMessage().contains("MutexGuard"),
                "generator must retain no-yield guard authority: " + failure.getMessage());
    }

    @Test
    void generatorMayCooperateOnceItsGuardIsReleased() throws Exception {
        assertEquals("7", run("""
                define class Counter as
                  pub let int value = 0;
                end
                generator fnc values(): int {
                  val mutex = Mutex.new(new Counter());
                  val lock_guard = mutex.lock();
                  lock_guard.value = 7;
                  lock_guard.release();
                  rt cooperate;
                  yield 7;
                  return;
                }
                pub async routine main(): void {
                  for const value of values() do
                    stdio.stdout.write(value);
                  done
                  return;
                }
                """));
    }

    @Test
    void explicitRtCooperateCannotSuspendALiveMutexGuard() {
        RuntimeException error = assertThrows(RuntimeException.class, () -> run("""
                define class Counter as
                  pub let int value = 0;
                end
                pub async routine main(): void {
                  val mutex = Mutex.new(new Counter());
                  val lock_guard = mutex.lock();
                  rt cooperate;
                  lock_guard.release();
                  return;
                }
                """));
        assertTrue(error.getMessage().contains("MutexGuard"),
                "guard violation must fail closed: " + error.getMessage());
    }

    @Test
    void explicitRtCooperateWorksImmediatelyAfterGuardRelease()
            throws Exception {
        assertEquals("released-then-cooperated", run("""
                define class Counter as
                  pub let int value = 0;
                end
                pub async routine main(): void {
                  val mutex = Mutex.new(new Counter());
                  val lock_guard = mutex.lock();
                  lock_guard.value = lock_guard.value + 1;
                  lock_guard.release();
                  rt cooperate;
                  stdio.stdout.write("released-then-cooperated");
                  return;
                }
                """));
    }

    @Test
    void overdueWhileLoopNeverYieldsWithGuardButCooperatesAfterRelease()
            throws Exception {
        String output = run("""
                define class Counter as
                  pub let int value = 0;
                end
                pub async routine main(): void {
                  val mutex = Mutex.new(new Counter());
                  val lock_guard = mutex.lock();
                  let i = 0;
                  while (i < 1024) do
                    lock_guard.value = lock_guard.value + 1;
                    set i <- i + 1;
                  done
                  stdio.stdout.write(lock_guard.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  lock_guard.release();

                  // The dispatch has already exhausted its budget. A newly
                  // safe backedge must cooperate immediately, rather than
                  // waiting for another full 64-backedge polling batch.
                  let resumed = 0;
                  while resumed < 1 do
                    set resumed <- resumed + 1;
                  done
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  return;
                }
                """);
        assertTrue(output.startsWith("1024|0|"), output);
        assertTrue(Long.parseLong(output.substring("1024|0|".length())) > 0,
                "release of an overdue lexical guard must restore fairness");
    }

    @Test
    void infiniteCpuActorDoesNotStarvePeerWithOneSharedCarrier()
            throws Exception {
        // Both actors deliberately use the SHARED lane. With one physical
        // worker, a non-cooperating infinite loop deadlocks the peer output.
        // Keep this scoped to the test to avoid changing other contexts.
        String setting = "ores.runtime.actor.shared.parallelism";
        String before = System.getProperty(setting);
        System.setProperty(setting, "1");
        try {
            String output = run("""
                    define serial actor Greedy as
                      state { let int spins; }

                      on_start(): void {
                        self.handle_state(critical-write |s| -> { s.spins = 0; });
                        return;
                      }

                      receive(ActorMail<String> mail): void {
                        self.send("entered");
                        while (true) do
                          self.handle_state(critical-write |s| -> { s.spins = s.spins + 1; });
                        done
                      }
                    end

                    define actor Peer as
                      receive(ActorMail<String> mail): void {
                        self.send("peer");
                        self.end();
                        return;
                      }
                    end

                    pub async routine main(): void {
                      val greedy = spawn Greedy();
                      val peer = spawn Peer();
                      await greedy.get_ready();
                      await peer.get_ready();

                      greedy.send("begin");
                      // Admission barrier: greedy has reached receive before
                      // the peer is submitted, not merely been enqueued.
                      val entered = (await greedy.outputs.next()).value.unwrap();
                      peer.send("begin");
                      val reply = (await peer.outputs.next()).value.unwrap();
                      stdio.stdout.write(reply.value);
                      stdio.stdout.write("|");
                      stdio.stdout.write(process.descriptor.source_loop_cooperates);

                      // Cancellation must release the actual executing actor;
                      // no forced thread stop or guest-stack unwinding.
                      greedy.cancel();
                      val greedy_end = trap! await greedy.get_done();
                      await peer.get_done();
                      return;
                    }
                    """);
            assertTrue(output.startsWith("peer|"),
                    "peer starved or failed to execute: " + output);
            long handoffs = Long.parseLong(output.substring("peer|".length()));
            assertTrue(handoffs > 0,
                    "an infinite source loop must release its physical carrier");
        } finally {
            if (before == null) System.clearProperty(setting);
            else System.setProperty(setting, before);
        }
    }

    @Test
    void synchronousReceiveHelperLoopPreservesOneLogicalMessageAndCooperates()
            throws Exception {
        // A nested plain synchronous function must carry its heap-owned
        // call/loop continuation through the same actor SourceTask trampoline.
        // This tests a transitive loop, rather than a loop directly in receive.
        String output = run("""
                define serial actor Worker as
                  state { let int count; }
                  count_in_helper(n: int): int {
                    let result = 0;
                    for (let i = 0; i < n; set i <- i + 1) do
                      set result <- result + 1;
                    done
                    return result;
                  }
                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.count = 0; });
                    return;
                  }
                  receive(ActorMail<String> mail): void {
                    if mail.value == "first"; do
                      val next_count = self.count_in_helper(4096);
                      self.handle_state(critical-write |s| -> { s.count = next_count; });
                      self.send(self.handle_state(critical-read |s| -> s.count));
                      return;
                    fi
                    if mail.value == "second"; do
                      self.send(self.handle_state(critical-read |s| -> s.count) + 1);
                      self.end();
                    fi
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send("first");
                  worker.send("second");
                  val first = (await worker.outputs.next()).value.unwrap();
                  val second = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(first.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(second.value);
                  await worker.get_done();
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  return;
                }
                """);
        assertTrue(output.startsWith("4096|4097|"),
                "nested synchronous call replayed or admitted a newer message: " + output);
        long cooperates = Long.parseLong(output.substring("4096|4097|".length()));
        assertTrue(cooperates > 0,
                "a nested synchronous helper loop must release the carrier without explicit await");
    }

    @Test
    void synchronousFreeFunctionCpuLoopRemainsScalarAcrossActorCall(@TempDir Path scratch)
            throws Exception {
        // A free synchronous helper reached from receive must not run its CPU
        // backedges inline or implicitly change its scalar return to Future.
        Files.writeString(scratch.resolve("helper.atto"), """
                pub fnc count_in_helper(n: int): int {
                  let value = 0;
                  while value < n do
                    set value <- value + 1;
                  done
                  return value;
                }
                """);
        Path entry = scratch.resolve("main.atto");
        Files.writeString(entry, """
                import fnc count_in_helper from "./helper.atto";

                define actor Worker as
                  receive(ActorMail<String> mail): void {
                    self.send(imports::count_in_helper(4096));
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send("count");
                  val result = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(result.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  await worker.get_done();
                  return;
                }
                """);
        var out = new ByteArrayOutputStream();
        var linked = LinkedProgramRunner.run(entry, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), Set.of(), Map.of(), out,
                new ByteArrayOutputStream());
        assertEquals(2, linked.units().size());
        String output = out.toString(StandardCharsets.UTF_8);
        assertTrue(output.startsWith("4096|"),
                "synchronous source helper did not preserve scalar result: " + output);
        assertTrue(Long.parseLong(output.substring("4096|".length())) > 0,
                "free synchronous CPU loop must yield from actor SourceTask");
    }

    @Test
    void twoInfiniteNestedHelperActorsCannotStarveSingleCarrierPeer()
            throws Exception {
        // Both same-class actor instances run nested synchronous CPU loops.
        // On one SHARED carrier, neither may monopolize the scheduler;
        // STOP/get_done must fence both physical logical continuations.
        final String setting = "ores.runtime.actor.shared.parallelism";
        final String before = System.getProperty(setting);
        System.setProperty(setting, "1");
        try {
            String output = runAtto("""
                    define actor Greedy as
                      spin_forever(): void {
                        while true do
                          let n = 1 + 1;
                        done
                      }

                      receive(ActorMail<String> mail): void {
                        self.send("entered");
                        self.spin_forever();
                      }
                    end

                    define actor Peer as
                      receive(ActorMail<String> mail): void {
                        self.send("peer");
                        self.end();
                        return;
                      }
                    end

                    pub async routine main(): void {
                      val first = spawn Greedy();
                      val second = spawn Greedy();
                      val peer = spawn Peer();
                      await first.get_ready();
                      await second.get_ready();
                      await peer.get_ready();

                      first.send("start");
                      val first_entered = (await first.outputs.next()).value.unwrap();
                      // The second helper must be admitted even though the
                      // first has already entered its infinite CPU loop.
                      second.send("start");
                      val second_entered = (await second.outputs.next()).value.unwrap();
                      peer.send("start");
                      val reply = (await peer.outputs.next()).value.unwrap();
                      stdio.stdout.write(reply.value);
                      stdio.stdout.write("|");
                      stdio.stdout.write(process.descriptor.source_loop_cooperates);

                      first.cancel();
                      second.cancel();
                      val first_end = trap! await first.get_done();
                      val second_end = trap! await second.get_done();
                      await peer.get_done();
                      return;
                    }
                    """);
            assertTrue(output.startsWith("peer|"),
                    "two nested infinite helpers starved peer actor: " + output);
            assertTrue(Long.parseLong(output.substring("peer|".length())) > 0,
                    "a nested synchronous loop did not yield its carrier");
        } finally {
            if (before == null) System.clearProperty(setting);
            else System.setProperty(setting, before);
        }
    }

    @Test
    void sustainedMailboxTrafficRemainsOrderedWhileInfiniteActorIsCooperating()
            throws Exception {
        String setting = "ores.runtime.actor.shared.parallelism";
        String before = System.getProperty(setting);
        System.setProperty(setting, "1");
        try {
            String output = run("""
                    define actor Greedy as
                      receive(ActorMail<String> mail): void {
                        self.send("entered");
                        while true do
                          let n = 1 + 1;
                        done
                      }
                    end

                    define serial actor Peer as
                      state { let int count; }
                      on_start(): void {
                        self.handle_state(critical-write |s| -> { s.count = 0; });
                        return;
                      }
                      receive(ActorMail<String> mail): void {
                        if mail.value == "stop" then
                          self.end();
                          return;
                        fi
                        self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                        self.send(self.handle_state(critical-read |s| -> s.count));
                        return;
                      }
                    end

                    pub async routine main(): void {
                      val greedy = spawn Greedy();
                      val peer = spawn Peer();
                      await greedy.get_ready();
                      await peer.get_ready();
                      greedy.send("start");
                      val entered = (await greedy.outputs.next()).value.unwrap();

                      // Each reply must make progress even though a separate
                      // shared-lane actor never voluntarily exits its loop.
                      let i = 1;
                      while i <= 64 do
                        peer.send("tick");
                        val reply = (await peer.outputs.next()).value.unwrap();
                        if reply.value != i then
                          stdio.stdout.write("replayed-or-reordered");
                          return;
                        fi
                        set i <- i + 1;
                      done
                      peer.send("stop");
                      greedy.cancel();
                      val greedy_end = trap! await greedy.get_done();
                      await peer.get_done();
                      stdio.stdout.write("64|");
                      stdio.stdout.write(process.descriptor.source_loop_cooperates);
                      return;
                    }
                    """);
            assertTrue(output.startsWith("64|"),
                    "progress or mailbox ordering failure: " + output);
            assertTrue(Long.parseLong(output.substring("64|".length())) >= 1,
                    "infinite CPU actor never returned its physical carrier");
        } finally {
            if (before == null) System.clearProperty(setting);
            else System.setProperty(setting, before);
        }
    }

    @Test
    void whileSourceSyntaxRetainsReductionCooperationAcrossAotCompatibleBackedges()
            throws Exception {
        String output = run("""
                async fnc count(): int {
                  let value = 0;
                  while value < 4000 do
                    set value <- value + 1;
                  done
                  return value;
                }
                pub async routine main(): void {
                  stdio.stdout.write(await count());
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  return;
                }
                """);
        assertTrue(output.startsWith("4000|"), output);
        assertTrue(Long.parseLong(output.substring("4000|".length())) > 0,
                "while must lower to the same resumable budgeted backedge");
    }

    @Test
    void recursiveSynchronousFunctionUsesHeapOwnedSourceTaskBoundary() throws Exception {
        assertEquals("4096", run("""
                fnc descend(n: int): int {
                  if n <= 0; do
                    return 0;
                  fi
                  return descend(n - 1) + 1;
                }

                pub async routine main(): void {
                  stdio.stdout.write(descend(4096));
                  return;
                }
                """));
    }

    @Test
    void mutuallyRecursiveFunctionsUseHeapOwnedSourceTaskBoundaries() throws Exception {
        assertEquals("true", run("""
                fnc even(n: int): bool {
                  if n <= 0; do
                    return true;
                  fi
                  return odd(n - 1);
                }

                fnc odd(n: int): bool {
                  if n <= 0; do
                    return false;
                  fi
                  return even(n - 1);
                }

                pub async routine main(): void {
                  stdio.stdout.write(even(4096));
                  return;
                }
                """));
    }

    @Test
    void recursiveInstanceMethodUsesHeapOwnedSourceTaskBoundary() throws Exception {
        assertEquals("4096", run("""
                define class Counter as
                  pub descend(int n): int {
                    if n <= 0; do
                      return 0;
                    fi
                    return self.descend(n - 1) + 1;
                  }
                end

                pub async routine main(): void {
                  val counter = new Counter();
                  stdio.stdout.write(counter.descend(4096));
                  return;
                }
                """));
    }

    @Test
    @Timeout(60)
    void oversubscribedNestedCpuActorsPreservePeerProgressAcrossCarrierCounts()
            throws Exception {
        final String setting = "ores.runtime.actor.shared.parallelism";
        final String previous = System.getProperty(setting);
        try {
            for (int carriers : new int[]{1, 2, 4}) {
                System.setProperty(setting, Integer.toString(carriers));
                int greedy = carriers + 1;
                StringBuilder source = new StringBuilder("""
                        define actor Greedy as
                          spin_forever(): void {
                            while true do
                              let n = 1 + 1;
                            done
                          }
                          receive(ActorMail<String> mail): void {
                            self.send("entered");
                            self.spin_forever();
                          }
                        end

                        define serial actor Peer as
                          state { let int count; }
                          on_start(): void {
                            self.handle_state(critical-write |s| -> { s.count = 0; });
                            return;
                          }
                          receive(ActorMail<String> mail): void {
                            if mail.value == "stop" then
                              self.end();
                              return;
                            fi
                            self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                            self.send(self.handle_state(critical-read |s| -> s.count));
                            return;
                          }
                        end

                        pub async routine main(): void {
                          val peer = spawn Peer();
                          await peer.get_ready();
                        """);
                for (int i = 0; i < greedy; i++) {
                    source.append("  val g").append(i).append(" = spawn Greedy();\n");
                    source.append("  await g").append(i).append(".get_ready();\n");
                }
                for (int i = 0; i < greedy; i++) {
                    source.append("  g").append(i).append(".send(\"start\");\n");
                    source.append("  val entered").append(i).append(" = (await g")
                          .append(i).append(".outputs.next()).value.unwrap();\n");
                }
                source.append("""
                          let i = 1;
                          while i <= 64 do
                            peer.send("tick");
                            val reply = (await peer.outputs.next()).value.unwrap();
                            if reply.value != i then
                              stdio.stdout.write("replayed-or-reordered");
                              return;
                            fi
                            set i <- i + 1;
                          done
                          peer.send("stop");
                        """);
                for (int i = 0; i < greedy; i++)
                    source.append("  g").append(i).append(".cancel();\n");
                for (int i = 0; i < greedy; i++)
                    source.append("  val end").append(i).append(" = trap! await g").append(i).append(".get_done();\n");
                source.append("""
                          await peer.get_done();
                          stdio.stdout.write("64|");
                          stdio.stdout.write(process.descriptor.source_loop_cooperates);
                          return;
                        }
                        """);
                assertTrue(!source.toString().contains("rt cooperate"));
                String output = runAtto(source.toString());
                assertTrue(output.startsWith("64|"), "carriers=" + carriers + ": " + output);
                long handoffs = Long.parseLong(output.substring(3));
                assertTrue(handoffs > 0, "no automatic handoffs: " + carriers);
                System.out.println("JAVA_OVERSUBSCRIBED_ACTOR_PASS carriers=" + carriers
                        + " greedy=" + greedy + " replies=64 handoffs=" + handoffs);
            }
        } finally {
            if (previous == null) System.clearProperty(setting);
            else System.setProperty(setting, previous);
        }
    }

    private static String runAtto(String sourceText) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(
                        OresLanguage.ID, sourceText, "two-infinite-actors.atto")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void trustedHostQuantumChangesActualSourceTaskCooperation() throws Exception {
        String source = """
                async fnc count(): int {
                  let total = 0;
                  for (let i = 0; i < 4096; set i <- i + 1) {
                    set total <- total + 1;
                  }
                  return total;
                }
                pub async fnc main(): void {
                  stdio.stdout.write(await count());
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  return;
                }
                """;
        String frequent = runConfigured(source, 128);
        String sparse = runConfigured(source, 65536);
        assertTrue(frequent.startsWith("4096|"), frequent);
        assertTrue(sparse.startsWith("4096|"), sparse);
        // The clock threshold is effectively disabled; allow independent watchdog
        // requests but require the frequent threshold to produce real handoffs.
        long frequentCount = Long.parseLong(frequent.substring("4096|".length()));
        long sparseCount = Long.parseLong(sparse.substring("4096|".length()));
        assertTrue(frequentCount >= 1, frequent);
        assertTrue(frequentCount > sparseCount, frequent + " vs " + sparse);
    }

    private static String runConfigured(String sourceText, int backedges) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, sourceText, "source-loop-quantum.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).allowExperimentalOptions(true)
                .option("ores.SourceQuantumBackedges", Integer.toString(backedges))
                .option("ores.SourceQuantumNanos", Long.toString(Long.MAX_VALUE))
                .out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private static String run(String sourceText) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(
                        OresLanguage.ID, sourceText, "source-loop-quantum.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
