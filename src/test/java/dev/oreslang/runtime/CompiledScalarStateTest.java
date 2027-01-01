package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class CompiledScalarStateTest {
    private record State(ActorRuntime.ActorId ownerActorId, CompiledScalarState compiledScalarState)
            implements ActorRuntime.ActorOwnedGuestState { }

    @Test
    void compiledImageOwnsStateWithRollbackAndRetirementFence() throws Exception {
        try (var store = new SharedCodeImageStore(); var runtime = new ActorRuntime()) {
            var image = store.publishCompiled("compiled-test", "a".repeat(64));
            var other = store.publishCompiled("foreign-test", "b".repeat(64));
            assertThrows(SecurityException.class, () -> CompiledScalarState.allocate(image, "Owner",
                    Map.of("count", 0L), Set.of(), false));
            var region = new AtomicReference<CompiledScalarState>();
            var escaped = new AtomicReference<CompiledScalarState.Loan>();
            var error = new AtomicReference<Throwable>();
            var checked = new CountDownLatch(1);
            var executor = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(String type,
                        ActorRuntime.ActorContext<Object> context) {
                    assertThrows(SecurityException.class, () -> CompiledScalarState.allocate(other, type,
                            Map.of("count", 0L), Set.of(), false));
                    CompiledScalarState state = CompiledScalarState.allocate(image, type,
                            Map.of("count", 0L, "fixed", true), Set.of("fixed"), false);
                    region.set(state);
                    return new State(context.self().id(), state);
                }
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState raw,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) {
                    try {
                        CompiledScalarState state = raw.compiledScalarState();
                        assertThrows(ArithmeticException.class, () -> state.write(loan -> {
                            loan.writeInt("count", 1);
                            assertEquals(1, loan.readInt("count"));
                            throw new ArithmeticException("rollback");
                        }));
                        assertEquals(0L, state.<Long>read(loan -> loan.readInt("count")));
                        assertThrows(SecurityException.class, () -> state.write(loan -> {
                            loan.writeInt("count", 2);
                            loan.writeBool("fixed", false);
                            return null;
                        }));
                        assertEquals(0L, state.<Long>read(loan -> loan.readInt("count")));
                        assertTrue(state.<Boolean>read(loan -> loan.readBool("fixed")));
                        assertEquals(3L, state.<Long>write(loan -> {
                            loan.writeInt("count", 3);
                            escaped.set(loan);
                            return loan.readInt("count");
                        }));
                        assertThrows(IllegalStateException.class, () -> escaped.get().readInt("count"));
                        assertThrows(SecurityException.class, () -> state.read(loan -> {
                            loan.writeInt("count", 4);
                            return null;
                        }));
                        assertEquals(3L, state.<Long>read(loan -> loan.readInt("count")));
                    } catch (Throwable failure) {
                        error.set(failure);
                    } finally {
                        checked.countDown();
                        context.self().stop();
                    }
                }
            };
            var actor = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, executor, "Owner");
            actor.send(1L);
            assertTrue(checked.await(5, TimeUnit.SECONDS));
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            assertNull(error.get());
            assertNotNull(region.get());
            assertTrue(region.get().region().isReclaimed());
        }
    }
}
