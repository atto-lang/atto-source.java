package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

final class SourceActorSpawnExecutionTest {

    @Test
    void spawnRunsOnStartReceiveAndDoneAcrossActorKinds() throws Exception {
        String program = """
                define serial actor SharedWorker as
                  state { let int started; }

                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.started = 1; });
                    return;
                  }

                  receive(ActorMail<String> mail): void {
                    if self.handle_state(critical-read |s| -> s.started) != 1; do
                      return;
                    fi
                    if mail.value == "stop"; do
                      self.end();
                    fi
                    return;
                  }
                end

                define isoactor PrivateWorker as
                  receive(ActorMail<String> mail): void {
                    self.end();
                    return;
                  }
                end

                define untrusted actor SandboxedWorker as
                  receive(ActorMail<String> mail): void {
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val shared = spawn SharedWorker();
                  val privateWorker = spawn PrivateWorker();
                  val sandboxed = spawn SandboxedWorker();

                  await shared.get_ready();
                  await privateWorker.get_ready();
                  await sandboxed.get_ready();

                  shared.send("stop");
                  privateWorker.send("stop");
                  sandboxed.send("stop");

                  await shared.get_done();
                  await privateWorker.get_done();
                  await sandboxed.get_done();

                  stdio.stdout.write("actors-done");
                  return;
                }
                """;

        assertEquals("actors-done", run(program, "source-actor-spawn.ores"));
    }

    @Test
    void sharedActorsReuseCodeWithoutSharingMutableActorState() throws Exception {
        String program = """
                define serial actor Counter as
                  state { let int count; }

                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.count = 0; });
                    return;
                  }

                  receive(ActorMail<String> mail): void {
                    self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                    self.send(self.handle_state(critical-read |s| -> s.count));
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val left = spawn Counter();
                  val right = spawn Counter();

                  await left.get_ready();
                  await right.get_ready();

                  left.send("go");
                  right.send("go");

                  val leftOut = (await left.outputs.next()).value.unwrap();
                  val rightOut = (await right.outputs.next()).value.unwrap();

                  stdio.stdout.write(leftOut.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(rightOut.value);

                  await left.get_done();
                  await right.get_done();
                  return;
                }
                """;

        assertEquals(
                "1|1",
                run(program, "source-shared-code-distinct-state.ores"),
                "actors may share immutable code identity but never writable actor fields");
    }

    @Test
    void actorPrivateActorRefFieldOwnsChildAndSurvivesReceiveAwait() throws Exception {
        String program = resource("/parity/actorref-child-capability-v1.ores");
        assertEquals(
                "ee4ad7fc2cf932b11ef3b8565ea2f3aad13816230c5878743082bd93858cfc5e",
                sha256(program),
                "fixture bytes: ActorRef child capability v1, with Producer marked serial and Parent's receive marked susp");

        assertEquals(
                "42",
                run(program, "actorref-child-capability-v1.ores"),
                "actor-private ActorRef fields must retain a structured child capability across await");
    }

    @Test
    void childOutputTypeProofIsIndependentOfDeclarationOrder() throws Exception {
        String program = resource("/parity/actorref-child-capability-v1.ores");
        int producer = program.indexOf("define serial actor Producer");
        int entry = program.indexOf("pub async routine main");
        assertTrue(producer > 0 && entry > producer);
        String reordered = program.substring(producer, entry) + program.substring(0, producer)
                + program.substring(entry);
        assertEquals("42", run(reordered, "actorref-child-capability-forward.ores"));
    }

    @Test
    void childOutputTypeProofRejectsMixedOrExternallyExtensibleProducer() throws Exception {
        String program = resource("/parity/actorref-child-capability-v1.ores");
        for (String invalid : new String[]{
                program.replace("self.send(mail.value + 1);", "self.send(\"mixed\"); self.send(mail.value + 1);"),
                program.replace("define actor Consumer", "define pub actor Consumer")
        }) {
            var failure = assertThrows(PolyglotException.class,
                    () -> run(invalid, "actorref-child-capability-unproven.ores"));
            assertTrue(failure.getMessage().contains("self.send outbound value must be a concrete owned/sendable data type"),
                    failure::getMessage);
        }
    }

    @Test
    void readyFailsWhenOnStartLeavesActorStateUninitialized() throws Exception {
        String program = """
                define actor Worker as
                  state { val int required; }

                  on_start(): void {
                    return;
                  }

                  receive(ActorMail<String> mail): void {
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  return;
                }
                """;

        PolyglotException failure =
                assertThrows(
                        PolyglotException.class,
                        () -> run(program, "source-actor-startup-failure.ores"));
        assertTrue(
                // #1223: the spawning guest sees the cause-free snapshot, not the
                // child's diagnostic text.
                failure.getMessage().contains("terminated: FAILURE"),
                failure.getMessage());
    }

    @Test
    void suspendingReceiveResumesBeforeLaterUserMail() throws Exception {
        String program = """
                define serial actor Worker as
                  state { let int phase; }

                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.phase = 0; });
                    return;
                  }

                  receive(ActorMail<String> mail): void {
                    if mail.value == "first"; do
                      self.handle_state(critical-write |s| -> { s.phase = 1; });
                      self.send("before");
                      rt cooperate;

                      if self.handle_state(critical-read |s| -> s.phase) != 1; do
                        self.send("interleaved");
                        return;
                      fi

                      self.handle_state(critical-write |s| -> { s.phase = 2; });
                      self.send("after");
                      return;
                    fi

                    if mail.value == "second"; do
                      if self.handle_state(critical-read |s| -> s.phase) == 2; do
                        self.send("second");
                      else
                        self.send("interleaved");
                      fi
                      self.end();
                    fi
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();

                  // Queue both messages before the first receive cooperates.
                  worker.send("first");
                  worker.send("second");

                  val a = (await worker.outputs.next()).value.unwrap();
                  val b = (await worker.outputs.next()).value.unwrap();
                  val c = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(a.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(b.value);
                  stdio.stdout.write("|");
                  stdio.stdout.write(c.value);

                  await worker.get_done();
                  return;
                }
                """;

        assertEquals(
                "before|after|second",
                run(program, "source-actor-suspending-receive.ores"));
    }

    @Test
    void awaitSpawnIsAReadinessBarrierThatReturnsTheActorRef() throws Exception {
        String program = """
                define serial actor WorkerActor as
                  state { let int initialized; }

                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.initialized = 1; });
                    return;
                  }

                  receive(ActorMail<String> mail): void {
                    if self.handle_state(critical-read |s| -> s.initialized) == 1; do
                      self.send("ready");
                    fi
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = await spawn WorkerActor();
                  worker.send("run");
                  val result = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(result.value);
                  await worker.get_done();
                  return;
                }
                """;
        assertEquals("ready", run(program, "source-await-spawn-ref.ores"));
    }

    @Test
    void awaitSpawnFailsWhenOnStartFails() throws Exception {
        String program = """
                define actor WorkerActor as
                  state { val int required; }

                  on_start(): void {
                    return;
                  }

                  receive(ActorMail<String> mail): void {
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = await spawn WorkerActor();
                  worker.send("unreachable");
                  return;
                }
                """;
        PolyglotException error = assertThrows(
                PolyglotException.class,
                () -> run(program, "source-await-spawn-failure.ores"));
        assertTrue(error.getMessage().contains("terminated: FAILURE"),
                error.getMessage());
    }

    @Test
    void actorLifecycleAwaitObserversAreReusableAndDirectAwaitMeansReady() throws Exception {
        String program = """
                define actor Worker as
                  receive(ActorMail<String> message): void {
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();

                  await worker;
                  await worker;

                  val ready = worker.get_ready();
                  await ready;
                  await ready;

                  worker.send("finish");

                  val done_observer = worker.get_done();
                  await done_observer;
                  await done_observer;

                  stdio.stdout.write("lifecycle-observers-reusable");
                  return;
                }
                """;

        assertEquals(
                "lifecycle-observers-reusable",
                run(program, "source-actor-lifecycle-repeated-await.ores"),
                "ActorRef/ready/done lifecycle observation must be non-consuming");
    }

    @Test
    void actorLifecycleReadyPersistsAfterPhysicalDone() throws Exception {
        String program = """
                define actor Worker as
                  receive(ActorMail<String> mail): void {
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();
                  val firstReady = worker.get_ready();
                  val secondReady = worker.get_ready();
                  await firstReady;
                  await worker;
                  worker.send("finish");
                  val firstDone = worker.get_done();
                  val secondDone = worker.get_done();
                  await secondDone;
                  await firstDone;
                  await firstDone;
                  await secondReady;
                  await firstReady;
                  await worker;
                  await worker.get_done();
                  stdio.stdout.write("ready-after-done-reusable");
                  return;
                }
                """;

        assertEquals(
                "ready-after-done-reusable",
                run(program, "source-actor-ready-after-done-reusable.ores"),
                "physical DONE must not consume or invalidate settled READY/DONE observers");
    }

    @Test
    void actorLifecycleMethodsReturnAwaitableFuturesAndRejectPropertyAccess() throws Exception {
        String valid = """
                define actor Worker as
                  receive(ActorMail<String> message): void {
                    self.end();
                    return;
                  }
                end

                pub async routine main(): void {
                  val worker = spawn Worker();
                  val initialized = worker.get_ready();
                  await initialized;
                  worker.send("finish");
                  val finalized = worker.get_done();
                  await finalized;
                  stdio.stdout.write("finished");
                  return;
                }
                """;
        assertEquals("finished", run(valid, "source-actor-future-getters.ores"));

        for (String forbidden : java.util.List.of(
                "await worker.ready;",
                "await worker.done;",
                "await worker.get_ready(1);",
                "await worker.get_done(1);",
                "await worker.get_ready;",
                "await worker.get_done;")) {
            String source = """
                    define actor Worker as
                      receive(ActorMail<String> message): void {
                        self.end();
                        return;
                      }
                    end
                    pub async routine main(): void {
                      val worker = spawn Worker();
                      """ + forbidden + """
                      
                      worker.stop();
                      return;
                    }
                    """;
            assertThrows(PolyglotException.class,
                    () -> run(source, "source-actor-bad-lifecycle-access.ores"),
                    forbidden + " must not be accepted");
        }
    }

    @Test
    void emptyGroupedSpawnUsesRealActorReadinessReceiveAndTermination() throws Exception {
        String source = """
                define serial actor Worker as
                  state { let int initialized; }
                  on_start(): void {
                    self.handle_state(critical-write |s| -> { s.initialized = 42; });
                    return;
                  }
                  receive(ActorMail<String> mail): void {
                    self.send(self.handle_state(critical-read |s| -> s.initialized));
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val worker = await spawn Worker() OPTIONS;
                  worker.send("run");
                  val result = (await worker.outputs.next()).value.unwrap();
                  stdio.stdout.write(result.value);
                  await worker.get_done();
                  return;
                }
                """;
        for (String options : java.util.List.of("", "with {}", "with { schedule {} resources {} init {} }")) {
            assertEquals("42", run(source.replace("OPTIONS", options), "grouped-spawn-empty.ores"));
        }
        for (String options : java.util.List.of(
                "with { schedule { max_parallelism = 1; } }",
                "with { resources { heap_size = 1024; } }",
                "with { init { seed = 42; } }")) {
            assertThrows(PolyglotException.class,
                    () -> run(source.replace("OPTIONS", options), "grouped-spawn-nonempty.ores"));
        }
    }

    private static String resource(String path) throws Exception {
        try (InputStream input =
                SourceActorSpawnExecutionTest.class.getResourceAsStream(path)) {
            assertNotNull(input, "missing test resource " + path);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String run(String sourceText, String name) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source =
                Source.newBuilder(OresLanguage.ID, sourceText, name)
                        .mimeType(OresLanguage.MIME_TYPE)
                        .build();

        try (Context context =
                Context.newBuilder(OresLanguage.ID)
                        .allowAllAccess(false)
                        .out(output)
                        .build()) {
            context.eval(source);
        }

        return output.toString(StandardCharsets.UTF_8);
    }
}
