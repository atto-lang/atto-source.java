package dev.oreslang.runtime;

import static dev.oreslang.runtime.ReadyQueuePolicies.Algorithm.FIFO;
import static dev.oreslang.runtime.ReadyQueuePolicies.Algorithm.LOCALITY;
import static dev.oreslang.runtime.ReadyQueuePolicies.Pool.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class ReadyQueuePoliciesTest {
    private static final String ACTOR_BACKEND = "ores.runtime.carriers";

    @Test
    void omittedPoolsPreserveDefaultsAndLegacyAffinity() {
        var mixed = ReadyQueuePolicies.parse("root=fifo,untrusted=locality", "none", "");
        assertEquals(FIFO, mixed.root());
        assertEquals(LOCALITY, mixed.control());
        assertEquals(FIFO, mixed.actor(SHARED));
        assertEquals(FIFO, mixed.actor(ISOLATED));
        assertEquals(LOCALITY, mixed.actor(UNTRUSTED));

        var pinned = ReadyQueuePolicies.parse("root=fifo", "cpu", "4,9");
        assertEquals(FIFO, pinned.root());
        assertEquals(LOCALITY, pinned.actor(SHARED));
        assertArrayEquals(new int[] {4, 9}, pinned.pinnedCpus());
        assertThrows(IllegalArgumentException.class,
                () -> ReadyQueuePolicies.parse("isolated=fifo", "cpu", "4,9"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "rr", "root=", "actor=fifo", "root=fifo,", "root=fifo,root=locality"})
    void rejectsInvalidOverrides(String value) {
        assertThrows(IllegalArgumentException.class,
                () -> ReadyQueuePolicies.parse(value, "lane", ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"java", "auto"})
    void vmBindsActorPlacementBeforeAdmissionAndRetainsSeparatePools(String backend)
            throws Exception {
        String policy = ReadyQueuePolicies.PROPERTY;
        String previousPolicy = System.setProperty(policy,
                "root=fifo,control=fifo,shared=fifo,isolated=locality,untrusted=fifo");
        String previousBackend = System.setProperty(ACTOR_BACKEND, backend);
        try (OresVM vm = OresVM.create(Runnable::run)) {
            // A later config source cannot change the policy already selected by this VM.
            System.setProperty(policy, "locality");
            assertEquals(Map.of("root_ready_queue", "fifo", "control_ready_queue", "fifo",
                    "shared_ready_queue", "fifo", "isolated_ready_queue", "locality",
                    "untrusted_ready_queue", "fifo"), vm.readyQueueDiagnostics());

            var config = new ActorRuntime.DispatcherConfig(2, 2, 8, 64);
            ActorRuntime actors = vm.createActorRuntime(IsolatePolicy.developer(),
                    config, ActorRuntime.TurnExecutor.direct());
            var shared = actors.spawnShared(ReadyQueuePoliciesTest::recordWorker);
            var isolated = actors.spawnPrivate(ReadyQueuePoliciesTest::recordWorker);
            var untrusted = actors.spawnUntrusted(ReadyQueuePoliciesTest::recordWorker);
            assertEquals("none", actors.placementFor(shared).orElseThrow().affinity());
            assertEquals("lane", actors.placementFor(isolated).orElseThrow().affinity());
            assertEquals("none", actors.placementFor(untrusted).orElseThrow().affinity());
            assertEquals(new ActorRuntime.ActorCarrierCounts(1, 2, 2), actors.startedActorCarriers());
            shared.send(1);
            isolated.send(2);
            untrusted.send(3);
            long sharedWorker = workerOf(shared);
            long isolatedWorker = workerOf(isolated);
            long untrustedWorker = workerOf(untrusted);
            assertNotEquals(sharedWorker, isolatedWorker);
            assertNotEquals(sharedWorker, untrustedWorker);
            assertNotEquals(isolatedWorker, untrustedWorker);
            shared.done().get(5, TimeUnit.SECONDS);
            isolated.done().get(5, TimeUnit.SECONDS);
            untrusted.done().get(5, TimeUnit.SECONDS);
        } finally {
            restore(policy, previousPolicy);
            restore(ACTOR_BACKEND, previousBackend);
        }
    }

    @Test
    void callerOwnedAdmissionReportsItsOwnQueue() {
        var caller = new LinkedBlockingQueue<Runnable>();
        try (OresVM vm = OresVM.create(Runnable::run, caller::add)) {
            assertEquals("caller", vm.readyQueueDiagnostics().get("root_ready_queue"));
            assertEquals("caller", vm.readyQueueDiagnostics().get("control_ready_queue"));
        }
    }

    private static ActorRuntime.Behavior<Integer> recordWorker(ActorRuntime.ActorContext<Integer> ignored) {
        return (message, turn) -> {
            turn.runtime().emitCurrentActorOutput(Thread.currentThread().threadId());
            turn.self().stop();
        };
    }

    private static long workerOf(ActorRuntime.ActorRef<Integer> actor) throws Exception {
        var next = actor.outputs().next().get(5, TimeUnit.SECONDS);
        assertFalse(next.done());
        return assertInstanceOf(Long.class, next.value().value());
    }

    private static void restore(String name, String previous) {
        if (previous == null) System.clearProperty(name);
        else System.setProperty(name, previous);
    }
}
