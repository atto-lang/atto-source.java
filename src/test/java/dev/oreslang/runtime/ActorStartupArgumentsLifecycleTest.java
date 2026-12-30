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
}
