package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class SourceActorCodeExecutorTest {

    @Test
    void expiredAndCancelledRequestsDiscardLateRepliesAndKeepServing() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        var served = new java.util.concurrent.atomic.AtomicInteger();
        try (SharedCodeImageStore store = new SharedCodeImageStore();
             ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer())) {
            var image = store.publish("app/deadline.ores", Parser.parse("pub routine main(): void { return; }"));
            var executor = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
                        String type, ActorRuntime.ActorContext<Object> context) {
                    return new State(context.self().id());
                }
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context)
                        throws Exception {
                    served.incrementAndGet();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                    assertTrue(runtime.stageSourceReply(mail, mail.value()));
                    assertFalse(runtime.stageSourceReply(mail, "duplicate"));
                }
            };
            var ref = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), executor, "Probe");
            ref.ready().get(5, TimeUnit.SECONDS);
            for (long invalid : new long[]{0, -1, Long.MAX_VALUE})
                assertFalse(runtime.sourceRequest(ref, "skip", invalid).get(5, TimeUnit.SECONDS).ok());
            var expired = runtime.sourceRequest(ref, "expired", 100L);
            var cancelled = runtime.sourceRequest(ref, "cancelled", 5000L);
            assertTrue(cancelled.cancel(false));
            assertEquals("Request timed out", expired.get(5, TimeUnit.SECONDS).error().message());
            release.countDown();
            var next = runtime.sourceRequest(ref, "fresh", 5000L).get(5, TimeUnit.SECONDS);
            assertTrue(next.ok());
            try (var packet = next.value()) { assertEquals("fresh", packet.data()); }
            assertEquals(3, served.get());
            assertTrue(cancelled.isCancelled());
        } finally { release.countDown(); }
    }

    private static final class State implements ActorRuntime.ActorOwnedGuestState {
        private final ActorRuntime.ActorId owner;
        private int messages;

        private State(ActorRuntime.ActorId owner) {
            this.owner = owner;
        }

        @Override
        public ActorRuntime.ActorId ownerActorId() {
            return owner;
        }
    }

    private record Executor(SharedCodeImageStore.CodeImage codeImage)
            implements ActorRuntime.ActorCodeExecutor {

        @Override
        public ActorRuntime.ActorOwnedGuestState initializeActor(
                String actorTypeName,
                ActorRuntime.ActorContext<Object> context) {
            assertEquals("Worker", actorTypeName);
            assertSame(codeImage, context.codeImage().orElseThrow());
            assertTrue(context.currentMail().isEmpty(),
                    "startup must execute before any mailbox message");
            return new State(context.self().id());
        }

        @Override
        public void receiveActor(
                String actorTypeName,
                ActorRuntime.ActorOwnedGuestState rawState,
                ActorRuntime.ActorInboxMail<Object> mail,
                ActorRuntime.ActorContext<Object> context) {
            assertEquals("Worker", actorTypeName);
            State state = assertInstanceOf(State.class, rawState);
            assertEquals(context.self().id(), state.ownerActorId());
            assertEquals(context.self().id(), mail.recipient());
            assertEquals(0L, mail.sequence());
            assertEquals("stop", mail.value());
            assertEquals(mail, context.currentMail().orElseThrow());
            state.messages++;
            assertEquals(1, state.messages);
            context.self().stop();
        }
    }

    @Test
    void sourceActorStateIsCreatedOnActorDomainAndReceivesTypedEnvelope()
            throws Exception {
        Ast.Program program =
                Parser.parse("pub routine main(): void { return; }");

        try (SharedCodeImageStore store = new SharedCodeImageStore();
             ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer())) {
            SharedCodeImageStore.CodeImage image =
                    store.publish("app/main.ores", program);
            Executor executor = new Executor(image);

            for (ActorRuntime.ActorKind kind : ActorRuntime.ActorKind.values()) {
                ActorRuntime.ActorRef<Object> ref =
                        runtime.spawnCodeActor(
                                kind,
                                IsolatePolicy.developer(),
                                executor,
                                "Worker");

                assertSame(image, runtime.codeImageFor(ref).orElseThrow());
                assertNull(ref.ready().join());
                assertTrue(ref.isAlive());

                ref.send("stop");
                assertTrue(ref.awaitTermination(2, TimeUnit.SECONDS),
                        "actor kind " + kind);
                assertTrue(ref.failure().isEmpty(), "actor kind " + kind);
                assertNull(ref.done().join());
            }

            assertEquals(1, store.imageCount(),
                    "source actors must reuse the exact shared code image");
        }
    }

    /** The sender may exit as soon as it is told; the crashed actor must not look alive then. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"throws", "throws checked", "throws after a suspension"})
    void senderOfACrashedRequestIsToldOnlyAfterTheActorStopped(String how) throws Exception {
        Ast.Program program = Parser.parse("pub routine main(): void { return; }");
        var listening = new java.util.concurrent.CountDownLatch(1);
        OresFuture<Void> suspension = new OresFuture<>();
        try (SharedCodeImageStore store = new SharedCodeImageStore();
             ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer())) {
            SharedCodeImageStore.CodeImage image = store.publish("app/crash.ores", program);
            ActorRuntime.ActorCodeExecutor executor = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }

                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
                        String type, ActorRuntime.ActorContext<Object> context) {
                    return new State(context.self().id());
                }

                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context)
                        throws Exception {
                    if (how.endsWith("suspension")) {
                        context.runtime().suspendCurrentUserMailboxUntil(suspension);
                        return;
                    }
                    assertTrue(listening.await(5, TimeUnit.SECONDS));
                    if (how.endsWith("checked")) throw new java.io.IOException("crash");
                    throw new IllegalStateException("crash");
                }
            };
            var ref = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), executor, "Crash");
            ref.ready().get(5, TimeUnit.SECONDS);
            var aliveWhenTold = new java.util.concurrent.CompletableFuture<Boolean>();
            var reply = runtime.sourceRequest(ref, "ask");
            reply.whenCompleteRuntime((outcome, failure) -> aliveWhenTold.complete(ref.isAlive()));
            listening.countDown();
            suspension.failFromRuntime(new IllegalStateException("crash"));
            assertFalse(reply.get(5, TimeUnit.SECONDS).ok());
            assertFalse(aliveWhenTold.get(5, TimeUnit.SECONDS), "the actor still looked alive");
            assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void suspendedSourceReceiveRetainsLogicalMailAdmissionWithoutParkingCarrier()
            throws Exception {
        Ast.Program program = Parser.parse("pub routine main(): void { return; }");
        OresFuture<Void> releaseFirst = new OresFuture<>();
        var firstSuspended = new java.util.concurrent.CountDownLatch(1);
        var secondEntered = new java.util.concurrent.CountDownLatch(1);
        var receives = new java.util.concurrent.atomic.AtomicInteger();

        try (SharedCodeImageStore store = new SharedCodeImageStore();
             ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer())) {
            SharedCodeImageStore.CodeImage image = store.publish("app/serial.ores", program);
            ActorRuntime.ActorCodeExecutor executor = new ActorRuntime.ActorCodeExecutor() {
                @Override
                public SharedCodeImageStore.CodeImage codeImage() {
                    return image;
                }

                @Override
                public ActorRuntime.ActorOwnedGuestState initializeActor(
                        String actorTypeName,
                        ActorRuntime.ActorContext<Object> context) {
                    return new State(context.self().id());
                }

                @Override
                public void receiveActor(
                        String actorTypeName,
                        ActorRuntime.ActorOwnedGuestState rawState,
                        ActorRuntime.ActorInboxMail<Object> mail,
                        ActorRuntime.ActorContext<Object> context) {
                    assertEquals("SerialWorker", actorTypeName);
                    State state = assertInstanceOf(State.class, rawState);
                    assertEquals(context.self().id(), state.ownerActorId());
                    receives.incrementAndGet();
                    if ("first".equals(mail.value())) {
                        context.runtime().suspendCurrentUserMailboxUntil(releaseFirst);
                        firstSuspended.countDown();
                    } else if ("second".equals(mail.value())) {
                        secondEntered.countDown();
                        context.self().stop();
                    } else {
                        fail("unexpected user mail");
                    }
                }
            };
            ActorRuntime.ActorRef<Object> ref = runtime.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(),
                    executor, "SerialWorker");
            assertNull(ref.ready().join());
            ref.send("first");
            assertTrue(firstSuspended.await(2, TimeUnit.SECONDS),
                    "first receive must suspend without parking its actor carrier");
            ref.send("second");
            assertFalse(secondEntered.await(150, TimeUnit.MILLISECONDS),
                    "another mutable-state handler must not overtake the suspended logical turn");
            assertEquals(1, receives.get());
            assertTrue(releaseFirst.completeFromRuntime(null),
                    "resolving the owned barrier must complete exactly once");
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS),
                    "queued mail must resume after the original logical receive settles");
            assertTrue(ref.awaitTermination(2, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty(), "serial suspension must not terminate the actor");
            assertEquals(2, receives.get());
        }
    }

    @Test
    void reentrantSourceReceivesRetainTheirMailAndBoundOutOfOrderDrain() throws Exception {
        Ast.Program program = Parser.parse("pub routine main(): void { return; }");
        OresFuture<Void> firstGate = new OresFuture<>();
        var laterCompleted = new java.util.concurrent.CountDownLatch(31);
        var beyondWindow = new java.util.concurrent.CountDownLatch(1);
        var completionCount = new java.util.concurrent.atomic.AtomicInteger();
        try (SharedCodeImageStore store = new SharedCodeImageStore();
             ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer())) {
            var image = store.publish("app/concurrent.atto", program);
            ActorRuntime.ActorCodeExecutor executor = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
                        String type, ActorRuntime.ActorContext<Object> context) {
                    return new ActorRuntime.ActorOwnedGuestState() {
                        @Override public ActorRuntime.ActorId ownerActorId() { return context.self().id(); }
                        @Override public boolean reentrantSourceReceive() { return true; }
                    };
                }
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) {
                    assertSame(mail, context.currentMail().orElseThrow());
                    var result = context.runtime().startActorReceiveTask(resume -> {
                        assertSame(mail, context.currentMail().orElseThrow());
                        if (mail.sequence() == 0 && resume.initial()) return OresScheduler.await(firstGate);
                        completionCount.incrementAndGet();
                        if (mail.sequence() > 0 && mail.sequence() < 32) laterCompleted.countDown();
                        if (mail.sequence() == 32) beyondWindow.countDown();
                        return OresScheduler.done(null);
                    });
                    context.runtime().suspendCurrentUserMailboxUntil(result);
                }
            };
            var ref = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(),
                    executor, "ConcurrentWorker");
            ref.ready().join();
            for (int i = 0; i < 64; ++i) ref.send((long) i);
            var drained = ref.drain();
            assertTrue(laterCompleted.await(3, TimeUnit.SECONDS));
            assertFalse(drained.isDone(), "the first unresolved receive must fence contiguous drain");
            assertFalse(beyondWindow.await(200, TimeUnit.MILLISECONDS),
                    "out-of-order retirement cannot grow an unbounded sequence window");
            assertTrue(firstGate.completeFromRuntime(null));
            assertTrue(beyondWindow.await(3, TimeUnit.SECONDS));
            drained.get(3, TimeUnit.SECONDS);
            assertEquals(64, completionCount.get());
            ref.gracefulStop().join();
            assertTrue(ref.failure().isEmpty());
        }
    }

    @Test
    void sourceActorReadyFailsWhenInitializedStateClaimsWrongOwner()
            throws Exception {
        Ast.Program program =
                Parser.parse("pub routine main(): void { return; }");

        try (SharedCodeImageStore store = new SharedCodeImageStore();
             ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer())) {
            SharedCodeImageStore.CodeImage image =
                    store.publish("app/main.ores", program);

            ActorRuntime.ActorCodeExecutor bad =
                    new ActorRuntime.ActorCodeExecutor() {
                        @Override
                        public SharedCodeImageStore.CodeImage codeImage() {
                            return image;
                        }

                        @Override
                        public ActorRuntime.ActorOwnedGuestState initializeActor(
                                String actorTypeName,
                                ActorRuntime.ActorContext<Object> context) {
                            ActorRuntime.ActorId wrong =
                                    ActorRuntime.ActorId.create();
                            return () -> wrong;
                        }

                        @Override
                        public void receiveActor(
                                String actorTypeName,
                                ActorRuntime.ActorOwnedGuestState state,
                                ActorRuntime.ActorInboxMail<Object> mail,
                                ActorRuntime.ActorContext<Object> context) {
                            fail("mailbox handler must not run after startup ownership failure");
                        }
                    };

            ActorRuntime.ActorRef<Object> ref =
                    runtime.spawnCodeActor(
                            ActorRuntime.ActorKind.PRIVATE,
                            bad,
                            "Worker");

            assertThrows(RuntimeException.class, () -> ref.ready().join());
            assertTrue(ref.awaitTermination(2, TimeUnit.SECONDS));
            // #1223: ready sees the snapshot; the raw cause is on the host path.
            Throwable raw = ref.failure().orElseThrow();
            assertTrue(raw.getMessage().contains("does not match actor")
                            || (raw.getCause() != null
                                && raw.getCause().getMessage().contains("does not match actor")),
                    raw.toString());
        }
    }
}
