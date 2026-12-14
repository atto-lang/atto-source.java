package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.SupervisorChildRegistry;
import dev.oreslang.runtime.SupervisorProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class GeneratedSupervisorStopTest {
    private static final String DECLARATION = "define supervisor Root as end";

    @Test
    void emptyDeclarationGeneratesStopOnlyWithExplicitCompilerProfile() {
        var compiled = OresCompiler.compileStopOnlySupervisor(DECLARATION);
        assertEquals("Root", compiled.sourceName());
        assertFalse(compiled.explicitlyBoundFailure());
        assertFalse(compiled.awaitsStopAcknowledgment());
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(DECLARATION));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.compileStopOnlySupervisor(
                "define supervisor Root as on_start(): void { return; } end"));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.compileStopOnlySupervisor(
                DECLARATION + "\ndefine supervisor Other as end"));
    }

    @Test
    void generatedStopSettlesTheFailedChildOnceWithFullData() throws Exception {
        var compiled = OresCompiler.compileStopOnlySupervisor(DECLARATION);
        var developer = IsolatePolicy.developer();
        var smallMailbox = new IsolatePolicy(developer.capabilities(), developer.maxHeapBytes(),
                2, developer.maxWallTime());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var decisions = new LinkedBlockingQueue<SupervisorProcess.Resolution>();
        var firstTurn = new AtomicBoolean(true);
        ActorRuntime.TurnExecutor gatedCarrier = turn -> {
            if (firstTurn.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("test carrier timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            turn.run();
        };
        try (var runtime = new ActorRuntime(developer, ActorRuntime.DispatcherConfig.defaults(), gatedCarrier)) {
            var group = runtime.createActorGroup();
            try (var process = compiled.install(group, 1, decisions::add)) {
                ActorRuntime.ActorRef<String> child = group.spawnWorker(ActorRuntime.ActorKind.PRIVATE,
                        smallMailbox, factory -> (message, context) -> {
                            throw new IllegalStateException("test terminal failure: " + message);
                        });
                try {
                    child.send("fail");
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    child.send("queued");
                    var full = assertThrows(IllegalStateException.class, () -> child.send("overflow"));
                    assertTrue(full.getMessage().contains("mailbox limit"));
                    assertFalse(child.getDone().isDone());
                    assertTrue(decisions.isEmpty());
                } finally {
                    release.countDown();
                }
                var decision = decisions.poll(5, TimeUnit.SECONDS);
                assertNotNull(decision);
                assertEquals(child.id(), decision.notice().actorId());
                assertEquals(SupervisorProcess.Directive.STOP, decision.directive());
                assertTrue(child.getDone().isDone(), "STOP ran before the child retirement acknowledgement");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (process.resolved() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
                assertEquals(1, process.resolved());
                assertEquals(SupervisorChildRegistry.Phase.STOPPED,
                        group.childSnapshot(decision.notice().logicalChild().orElseThrow()).phase());
                assertThrows(IllegalStateException.class, () -> group.acknowledgeFinalizedStop(decision));
                assertTrue(decisions.isEmpty());
            } finally {
                group.close();
            }
        }
    }
}
