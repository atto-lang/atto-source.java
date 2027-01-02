package dev.oreslang.runtime;

import dev.oreslang.parser.Parser;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorStartupArgumentsLifecycleTest {
    @Test void packetIsSingleClaimAndRetiredOnReadyFailureOrEarlyStop() throws Exception {
        try (var store = new SharedCodeImageStore(); var runtime = new ActorRuntime()) {
            var image = store.publish("test-actor-startup", Parser.parse("define actor Worker as end"));
            var calls = new AtomicInteger();
            var executor = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(String type,
                        ActorRuntime.ActorContext<Object> context) {
                    throw new AssertionError("unexpected legacy startup");
                }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActorWithArgs(String type,
                        ActorRuntime.ActorContext<Object> context, List<Object> arguments) {
                    assertEquals(List.of(41L, "text"), arguments);
                    assertEquals(context.self().id(), ActorRuntime.currentActorId().orElseThrow());
                    if (calls.incrementAndGet() == 2) throw new IllegalStateException("startup test failure");
                    return () -> context.self().id();
                }
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) { }
            };

            var supplied = new ArrayList<Object>(List.of(41L, "text"));
            var first = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, executor, "Worker", supplied);
            assertTrue(runtime.sharedMemoryBytes() > 0);
            supplied.set(0, 0L);
            first.getReady().get(5, TimeUnit.SECONDS);
            first.getReady().get(5, TimeUnit.SECONDS);
            assertEquals(1, calls.get());
            assertEquals(0, runtime.sharedMemoryBytes());
            first.stop();
            assertTrue(first.awaitTermination(5, TimeUnit.SECONDS));

            var failed = runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, executor, "Worker", List.of(41L, "text"));
            assertTrue(runtime.privateMemoryBytes() > 0);
            assertThrows(java.util.concurrent.ExecutionException.class, () -> failed.getReady().get(5, TimeUnit.SECONDS));
            assertTrue(failed.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, runtime.privateMemoryBytes());

            var early = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, executor, "Worker", List.of(41L, "text"));
            early.stop();
            assertTrue(early.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
            assertEquals(0, runtime.sharedMemoryBytes());
            assertThrows(IllegalArgumentException.class, () -> runtime.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, executor, "Worker", List.of(new ArrayList<>())));
            assertThrows(IllegalArgumentException.class, () -> runtime.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, executor, "Worker", List.of("a".repeat(65537))));
            assertEquals(0, runtime.sharedMemoryBytes());
        }
    }

    @Test void selectedSupervisorOwnsTheExactIncarnationAndRespectsMailboxCeilings() throws Exception {
        var policy = IsolatePolicy.developer();
        var ceiling = new IsolatePolicy(policy.capabilities(), policy.maxHeapBytes(), 1, policy.maxWallTime());
        try (var store = new SharedCodeImageStore(); var runtime = new ActorRuntime(ceiling)) {
            var image = store.publish("workers-identity", Parser.parse("define actor Worker as end"));
            var executor = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(String type,
                        ActorRuntime.ActorContext<Object> context) {
                    assertEquals(1, context.policy().maxMailboxMessages());
                    return () -> context.self().id();
                }
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) { }
            };
            var grant = runtime.grantObservation(runtime.rootSupervisor(), 30000);
            assertThrows(IllegalArgumentException.class, () -> runtime.spawnWorkersCodeActor(
                    ActorRuntime.ActorKind.SHARED, executor, "Worker", List.of(), Integer.MAX_VALUE));
            assertTrue(runtime.observe(grant, 10).actors().isEmpty());
            var worker = runtime.spawnWorkersCodeActor(ActorRuntime.ActorKind.SHARED,
                    executor, "Worker", List.of(), 1);
            worker.getReady().get(5, TimeUnit.SECONDS);
            var denial = assertThrows(IllegalStateException.class, () -> runtime.spawnWorkersCodeActor(
                    ActorRuntime.ActorKind.SHARED, executor, "Worker", List.of(), 1));
            assertTrue(denial.getMessage().contains("E_SPAWN_QUOTA"));
            assertTrue(TrapFailurePolicy.isTrappable(denial, UnsupportedOperationException.class));
            assertFalse(TrapFailurePolicy.isTrappable(new java.util.concurrent.RejectedExecutionException(),
                    UnsupportedOperationException.class));
            assertEquals(1, runtime.rootSupervisionStats().reserved());
            assertEquals(1, runtime.workersSupervisionStats().orElseThrow().reserved());
            var observations = runtime.observe(grant, 10);
            assertEquals(2, observations.supervisors().size());
            assertEquals(1, observations.actors().size());
            var child = observations.supervisors().getLast();
            assertEquals(runtime.rootSupervisor().id().toString(), child.parentId());
            var observed = observations.actors().getFirst();
            assertEquals(child.id(), observed.supervisorId());
            assertEquals(worker.generation(), observed.generation());
            worker.stop();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, runtime.workersSupervisionStats().orElseThrow().reserved());
            assertEquals(0, runtime.rootSupervisionStats().reserved());
        }
    }

    @Test void workersFailureStaysWithTheImmediateSupervisorThroughRetry() throws Exception {
        try (var store = new SharedCodeImageStore(); var runtime = new ActorRuntime()) {
            var image = store.publish("workers-control", Parser.parse("define actor Worker as end"));
            var denied = new AtomicInteger();
            var executor = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(String type,
                        ActorRuntime.ActorContext<Object> context) {
                    assertThrows(SecurityException.class, runtime::workersSupervisionStats);
                    denied.incrementAndGet();
                    throw new IllegalStateException("startup failed");
                }
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) { }
            };
            var seen = new ArrayList<ActorRuntime.ActorFailureNotice>();
            assertFalse(runtime.handleWorkersFailure(seen::add));
            var ref = runtime.spawnWorkersCodeActor(ActorRuntime.ActorKind.SHARED,
                    executor, "Worker", List.of(), 1);
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> ref.getReady().get(5, TimeUnit.SECONDS));
            assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(1, denied.get());
            assertTrue(runtime.pollRootSupervisionControl().isEmpty());
            assertEquals(1, runtime.rootSupervisionStats().reserved());
            assertEquals(1, runtime.workersSupervisionStats().orElseThrow().pending());
            assertThrows(UnsupportedOperationException.class, () -> runtime.handleWorkersFailure(notice -> {
                seen.add(notice);
                assertEquals(ref.id(), notice.actor());
                assertEquals(ref.generation(), notice.generation());
                assertThrows(IllegalStateException.class, () -> runtime.handleWorkersFailure(seen::add));
                throw new UnsupportedOperationException("observer unavailable");
            }));
            assertTrue(runtime.handleWorkersFailure(seen::add));
            assertSame(seen.getFirst(), seen.getLast());
            assertEquals(2, seen.size());
            assertFalse(runtime.handleWorkersFailure(seen::add));
            assertEquals(0, runtime.workersSupervisionStats().orElseThrow().reserved());
            assertEquals(0, runtime.rootSupervisionStats().reserved());
            assertTrue(runtime.pollRootSupervisionControl().isEmpty());
        }
    }

    @Test void invalidHostFlagsNeverEnableCompatibilityOrEnlargeTheBudget() {
        assertTrue(ActorStartupProfile.requireExplicitSupervisor("1"));
        assertFalse(ActorStartupProfile.requireExplicitSupervisor("0"));
        assertFalse(ActorStartupProfile.requireExplicitSupervisor(null));
        assertEquals(8, ActorStartupProfile.workerLimit(null, 8));
        assertEquals(8, ActorStartupProfile.workerLimit("8", 8));
        assertEquals(1, ActorStartupProfile.workerLimit("1", 8));
        for (String value : List.of("", "01", "+1", "1 ", "9", "١", "2147483648", "-1")) {
            var strict = assertThrows(IllegalArgumentException.class,
                    () -> ActorStartupProfile.requireExplicitSupervisor(value));
            assertTrue(strict.getMessage().contains("E_SPAWN_POLICY"));
            var quota = assertThrows(IllegalArgumentException.class,
                    () -> ActorStartupProfile.workerLimit(value, 8));
            assertTrue(quota.getMessage().contains("E_SPAWN_POLICY"));
        }
        assertThrows(IllegalArgumentException.class, () -> ActorStartupProfile.workerLimit("0", 8));
    }
}
