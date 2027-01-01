package dev.oreslang.runtime;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.SupervisorStrategy.ChildSpec;
import dev.oreslang.runtime.SupervisorStrategy.Children;
import dev.oreslang.runtime.SupervisorStrategy.Mode;
import dev.oreslang.runtime.SupervisorStrategy.Restart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A child that ends only because its parent ended runs tear_down once and then
 * retires (retirement rule R8). Nothing else about its ending changes: it is
 * still reported as cancelled. Force-kill, a fatal host error and runtime close
 * admit no guest code in the subtree.
 */
@Timeout(60)
final class ActorParentEndTearDownTest {
    private static final class State implements ActorRuntime.ActorOwnedGuestState {
        private final ActorRuntime.ActorRef<Object> ref;
        private final ActorNativeArena heap;
        private final ActorRuntime.ActorMemorySlice slice;
        private volatile boolean heapOpenInTearDown;

        State(ActorRuntime.ActorContext<Object> context) {
            ref = context.self();
            heap = context.heap();
            slice = context.privateMemory().orElseThrow();
            slice.reserveHeap(4096);
        }

        @Override public ActorRuntime.ActorId ownerActorId() { return ref.id(); }
    }

    private static final class Worker implements ActorRuntime.ActorCodeExecutor {
        private final SharedCodeImageStore.CodeImage image;
        private final List<State> states = new CopyOnWriteArrayList<>();
        private final AtomicInteger tearDowns = new AtomicInteger();
        private final CountDownLatch busy = new CountDownLatch(1);
        private final CountDownLatch receiveMayEnd = new CountDownLatch(1);
        private final CountDownLatch tearDownEntered = new CountDownLatch(1);
        private volatile CountDownLatch tearDownMayEnd;
        private volatile boolean tearDownFails;

        Worker(SharedCodeImageStore.CodeImage image) { this.image = image; }

        @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }

        @Override
        public ActorRuntime.ActorOwnedGuestState initializeActor(
                String type, ActorRuntime.ActorContext<Object> context) {
            State state = new State(context);
            states.add(state);
            return state;
        }

        @Override
        public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                ActorRuntime.ActorInboxMail<Object> mail,
                ActorRuntime.ActorContext<Object> context) throws Exception {
            switch ((String) mail.value()) {
                case "busy" -> awaitUnlessInterrupted(busy, receiveMayEnd);
                case "busy-then-panic" -> {
                    awaitUnlessInterrupted(busy, receiveMayEnd);
                    throw new IllegalStateException("panic");
                }
                case "panic" -> throw new IllegalStateException("panic");
                case "link-error" -> throw new NoClassDefFoundError("fatal");
                default -> { }
            }
        }

        private static void awaitUnlessInterrupted(CountDownLatch entered, CountDownLatch release)
                throws InterruptedException {
            entered.countDown();
            assertTrue(release.await(20, TimeUnit.SECONDS), "released");
        }

        @Override
        public void tearDownActor(String type, ActorRuntime.ActorOwnedGuestState state,
                ActorRuntime.ActorContext<Object> context) throws Exception {
            State self = (State) state;
            self.heapOpenInTearDown = !self.heap.closed() && self.slice.usedBytes() > 0;
            tearDowns.incrementAndGet();
            tearDownEntered.countDown();
            CountDownLatch hold = tearDownMayEnd;
            if (hold != null) hold.await(20, TimeUnit.SECONDS);
            if (tearDownFails) throw new IllegalStateException("tear_down failed");
        }

        State only() {
            assertEquals(1, states.size(), "incarnations");
            return states.getFirst();
        }

        void requireRetired(int expectedTearDowns) throws Exception {
            State state = only();
            assertTrue(state.ref.awaitTermination(10, TimeUnit.SECONDS), "retired");
            assertEquals(expectedTearDowns, tearDowns.get(), "tear_down calls");
            assertEquals(expectedTearDowns == 1, state.heapOpenInTearDown, "memory was live in tear_down");
            assertTrue(state.heap.closed() && state.slice.closed(), "memory released");
            assertEquals(0, state.slice.usedBytes(), "charge returned");
        }
    }

    private final SharedCodeImageStore store = new SharedCodeImageStore();
    private final SharedCodeImageStore.CodeImage image = store.publish("parent-end/worker.at",
            Parser.parse("pub routine main(): void { return; }"));
    private final Worker first = new Worker(image);
    private final Worker second = new Worker(image);

    @AfterEach void closeStore() { store.close(); }

    private static ActorRuntime runtime(ActorRuntime.PhysicalStopDispatcher stops) {
        return new ActorRuntime(IsolatePolicy.developer(), new ActorRuntime.DispatcherConfig(4, 4, 64),
                ActorRuntime.TurnExecutor.direct(), ActorRuntime.ControlDispatcher.unavailable(), stops);
    }

    private static ChildSpec<Object> source(String name, Worker worker, Restart restart) {
        return ChildSpec.source(name, ActorRuntime.ActorKind.PRIVATE, IsolatePolicy.developer(),
                restart, worker, "Worker");
    }

    private SupervisorStrategy.SupervisorFactory<String> bothWorkers(Restart restart, int budget) {
        return SupervisorStrategy.supervisor(Mode.ONE_FOR_ONE, budget, Duration.ofMinutes(1),
                List.of(source("first", first, restart), source("second", second, Restart.TEMPORARY)),
                new Children());
    }

    private ActorRuntime.ActorRef<String> started(ActorRuntime runtime,
            ActorRuntime.BehaviorFactory<String> factory, Worker... workers) throws Exception {
        var supervisor = runtime.spawnShared(factory);
        supervisor.ready().get(10, TimeUnit.SECONDS);
        for (Worker worker : workers) until(() -> worker.states.size() == 1, "worker started");
        for (Worker worker : workers) worker.only().ref.ready().get(10, TimeUnit.SECONDS);
        return supervisor;
    }

    /** Panics the first worker until a budget of one restart is spent. */
    private void spendTheBudget() throws Exception {
        first.only().ref.send("panic");
        until(() -> first.states.size() == 2, "restarted once");
        first.states.getLast().ref.send("panic");
    }

    private static void until(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() - deadline < 0, what);
            Thread.sleep(1);
        }
    }

    /** Closing refuses a queued tear_down turn. The actor must still retire, without running it. */
    @Test
    void closeRetiresAnActorWhoseQueuedTearDownTurnWasRefused() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1, 1, 64))) {
            // Keyed actors share the private pool, so both use its only lane.
            var ending = runtime.spawnKeyedCodeActor(ActorRuntime.ActorKind.PRIVATE, IsolatePolicy.developer(),
                    first, "Worker");
            var busy = runtime.spawnKeyedCodeActor(ActorRuntime.ActorKind.PRIVATE, IsolatePolicy.developer(),
                    second, "Worker");
            ending.ready().get(10, TimeUnit.SECONDS);
            busy.send("busy");
            assertTrue(second.busy.await(10, TimeUnit.SECONDS));
            ending.gracefulStop(); // its tear_down turn waits for the only lane
            runtime.sealShutdownAdmission();
            second.receiveMayEnd.countDown();
            Thread.sleep(100); // the lane drops the refused turn before close stops the actor
            runtime.close();
            first.requireRetired(0);
        }
    }

    @Test
    void stoppingOrCancellingTheSupervisorTearsItsChildrenDown() throws Exception {
        for (boolean cancel : new boolean[] {false, true}) {
            Worker one = new Worker(image);
            Worker two = new Worker(image);
            try (ActorRuntime runtime = runtime(null)) {
                var supervisor = started(runtime, SupervisorStrategy.supervisor(Mode.ONE_FOR_ONE, 1,
                        Duration.ofMinutes(1), List.of(source("one", one, Restart.PERMANENT),
                                source("two", two, Restart.TEMPORARY)), new Children()), one, two);
                if (cancel) supervisor.cancel();
                else supervisor.stop();
                one.requireRetired(1);
                two.requireRetired(1);
                assertTrue(supervisor.awaitTermination(10, TimeUnit.SECONDS));
                // Observers still see a cancellation caused by the parent.
                assertInstanceOf(ActorRuntime.ActorCancelledException.class,
                        one.only().ref.failure().orElseThrow());
            }
        }
    }

    @Test
    void aChildThatExhaustsTheBudgetIsNotTornDownButItsSiblingIs() throws Exception {
        try (ActorRuntime runtime = runtime(null)) {
            var supervisor = started(runtime, bothWorkers(Restart.PERMANENT, 1), first, second);
            spendTheBudget();
            assertTrue(supervisor.awaitTermination(10, TimeUnit.SECONDS));
            assertInstanceOf(SupervisorStrategy.RestartIntensityExceededException.class,
                    supervisor.failure().orElseThrow());
            second.requireRetired(1);
            assertEquals(0, first.tearDowns.get(), "a panicked child ran tear_down");
            for (State each : first.states) {
                assertTrue(each.ref.awaitTermination(10, TimeUnit.SECONDS));
                assertTrue(each.heap.closed() && each.slice.closed());
            }
        }
    }

    @Test
    void aNestedSubtreeIsTornDownToItsLeaves() throws Exception {
        try (ActorRuntime runtime = runtime(null)) {
            var inner = bothWorkers(Restart.PERMANENT, 1);
            var root = started(runtime, SupervisorStrategy.supervisor(Mode.ONE_FOR_ONE, 1,
                    Duration.ofMinutes(1), List.of(new ChildSpec<>("inner", ActorRuntime.ActorKind.SHARED,
                            IsolatePolicy.developer(), Restart.PERMANENT, inner)), new Children()),
                    first, second);
            root.cancel();
            first.requireRetired(1);
            second.requireRetired(1);
            assertTrue(root.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void tearDownWaitsForTheRunningReceive() throws Exception {
        try (ActorRuntime runtime = runtime(null)) {
            var supervisor = started(runtime, bothWorkers(Restart.PERMANENT, 1), first, second);
            first.only().ref.send("busy");
            assertTrue(first.busy.await(10, TimeUnit.SECONDS));
            supervisor.cancel();
            second.requireRetired(1);
            assertEquals(0, first.tearDowns.get(), "tear_down overlapped a receive");
            first.receiveMayEnd.countDown();
            first.requireRetired(1);
        }
    }

    @Test
    void aChildThatPanicsWhileItsParentEndsIsNotTornDown() throws Exception {
        try (ActorRuntime runtime = runtime(null)) {
            var supervisor = started(runtime, bothWorkers(Restart.PERMANENT, 1), first, second);
            first.only().ref.send("busy-then-panic");
            assertTrue(first.busy.await(10, TimeUnit.SECONDS));
            supervisor.cancel();
            until(() -> !first.only().ref.isAlive(), "the child was told to end");
            first.receiveMayEnd.countDown();
            first.requireRetired(0);
            second.requireRetired(1);
        }
    }

    @Test
    void aChildAlreadyTearingDownKeepsGoing() throws Exception {
        first.tearDownMayEnd = new CountDownLatch(1);
        try (ActorRuntime runtime = runtime(null)) {
            var supervisor = started(runtime, bothWorkers(Restart.TEMPORARY, 1), first, second);
            Thread stopper = Thread.ofPlatform().start(() -> {
                try { first.only().ref.stop(); } catch (IllegalStateException slow) { /* held below */ }
            });
            assertTrue(first.tearDownEntered.await(10, TimeUnit.SECONDS));
            supervisor.cancel();
            second.requireRetired(1);
            first.tearDownMayEnd.countDown();
            first.requireRetired(1);
            assertTrue(first.only().ref.failure().isEmpty(), "its own clean stop stays clean");
            stopper.join();
        }
    }

    @Test
    void stoppingAChildAgainDoesNotRevokeItsTearDown() throws Exception {
        try (ActorRuntime runtime = runtime(null)) {
            var supervisor = started(runtime, bothWorkers(Restart.PERMANENT, 1), first, second);
            first.only().ref.send("busy");
            assertTrue(first.busy.await(10, TimeUnit.SECONDS));
            supervisor.cancel();
            until(() -> !first.only().ref.isAlive(), "the child was told to end");
            Thread stopper = Thread.ofPlatform().start(() -> {
                try { first.only().ref.stop(); } catch (IllegalStateException slow) { /* still busy */ }
            });
            stopper.join();
            first.receiveMayEnd.countDown();
            first.requireRetired(1);
        }
    }

    @Test
    void cancellingAChildItselfStillRevokesItsTearDown() throws Exception {
        try (ActorRuntime runtime = runtime(null)) {
            var supervisor = started(runtime, bothWorkers(Restart.PERMANENT, 1), first, second);
            first.only().ref.send("busy");
            assertTrue(first.busy.await(10, TimeUnit.SECONDS));
            supervisor.cancel();
            until(() -> !first.only().ref.isAlive(), "the child was told to end");
            first.only().ref.cancel();
            first.receiveMayEnd.countDown();
            first.requireRetired(0);
        }
    }

    @Test
    void aFailingTearDownStillRetiresTheSubtree() throws Exception {
        first.tearDownFails = true;
        try (ActorRuntime runtime = runtime(null)) {
            var supervisor = started(runtime, bothWorkers(Restart.PERMANENT, 1), first, second);
            supervisor.cancel();
            first.requireRetired(1);
            second.requireRetired(1);
            assertTrue(supervisor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    /** A hung tear_down may delay replacement, but its parent still hears of the failure. */
    @Test
    void aHungTearDownDoesNotHideItsSupervisorsFailure() throws Exception {
        second.tearDownMayEnd = new CountDownLatch(1);
        Children outer = new Children();
        try (ActorRuntime runtime = runtime(null)) {
            var inner = bothWorkers(Restart.PERMANENT, 1);
            started(runtime, SupervisorStrategy.supervisor(Mode.ONE_FOR_ONE, 1, Duration.ofMinutes(1),
                    List.of(new ChildSpec<>("inner", ActorRuntime.ActorKind.SHARED,
                            IsolatePolicy.developer(), Restart.PERMANENT, inner)),
                    outer, Duration.ofMillis(100)), first, second);
            spendTheBudget();
            assertTrue(second.tearDownEntered.await(10, TimeUnit.SECONDS));
            until(() -> outer.incompleteCleanups() == 1, "the outer supervisor was told");
            assertEquals(1, outer.starts("inner"), "replaced while its old subtree was still live");
            State held = second.only();
            assertFalse(held.heap.closed(), "memory freed under a running tear_down");
            second.tearDownMayEnd.countDown();
            until(() -> outer.starts("inner") == 2, "the subtree was replaced after it retired");
            assertTrue(held.ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(held.heap.closed() && held.slice.closed());
            assertEquals(1, second.tearDowns.get());
        }
    }

    @Test
    void aFatalHostErrorAdmitsNoMoreGuestCode() throws Exception {
        try (ActorRuntime runtime = runtime(null)) {
            var supervisor = started(runtime, bothWorkers(Restart.PERMANENT, 5), first, second);
            first.only().ref.send("link-error");
            assertTrue(supervisor.awaitTermination(10, TimeUnit.SECONDS));
            assertInstanceOf(SupervisorStrategy.FatalChildFailureException.class,
                    supervisor.failure().orElseThrow());
            first.requireRetired(0);
            second.requireRetired(0);
        }
    }

    @Test
    void runtimeCloseAdmitsNoGuestCode() throws Exception {
        try (ActorRuntime runtime = runtime(null)) {
            started(runtime, bothWorkers(Restart.PERMANENT, 1), first, second);
            runtime.close();
            first.requireRetired(0);
            second.requireRetired(0);
        }
    }

    /** Holds child STOPs until the test runs them, as a busy host dispatcher would. */
    private static final class QueuedStops implements ActorRuntime.PhysicalStopDispatcher {
        private final List<Runnable> queued = new ArrayList<>();

        @Override
        public synchronized void execute(Runnable stop, Consumer<Throwable> neverStarted) { queued.add(stop); }

        private synchronized List<Runnable> take() {
            List<Runnable> batch = List.copyOf(queued);
            queued.clear();
            return batch;
        }

        void runAll() throws InterruptedException {
            for (List<Runnable> batch = take(); !batch.isEmpty(); batch = take()) {
                List<Runnable> level = batch; // each STOP may queue the level below
                Thread other = Thread.ofPlatform().start(() -> level.forEach(Runnable::run));
                other.join();
            }
        }
    }

    private SupervisorStrategy.SupervisorFactory<String> nested(Children children) {
        return SupervisorStrategy.supervisor(Mode.ONE_FOR_ONE, 1, Duration.ofMinutes(1),
                List.of(new ChildSpec<>("inner", ActorRuntime.ActorKind.SHARED,
                        IsolatePolicy.developer(), Restart.PERMANENT, bothWorkers(Restart.PERMANENT, 1))),
                children);
    }

    /** Stops or cancels without waiting for a subtree that the test holds open. */
    private static void beginEnding(ActorRuntime.ActorRef<String> supervisor, boolean cancel) throws Exception {
        if (cancel) {
            supervisor.cancel();
            return;
        }
        Thread.ofPlatform().start(() -> {
            try { supervisor.stop(); } catch (IllegalStateException slow) { /* held open */ }
        }).join();
    }

    @Test
    void forceKillAdmitsNoGuestCodeEvenWhenChildrenStopLater() throws Exception {
        QueuedStops stops = new QueuedStops();
        try (ActorRuntime runtime = runtime(stops)) {
            runtime.setForceCancellationTreeHook(request -> true);
            var root = started(runtime, nested(new Children()), first, second);
            assertTrue(root.forceCancel());
            stops.runAll();
            first.requireRetired(0);
            second.requireRetired(0);
            assertTrue(root.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void forceKillAfterAStopOrCancelBeganRevokesPendingTearDowns() throws Exception {
        for (boolean nested : new boolean[] {false, true}) {
            for (boolean cancel : new boolean[] {false, true}) {
                ActorParentEndTearDownTest each = new ActorParentEndTearDownTest();
                try (ActorRuntime runtime = runtime(null)) {
                    runtime.setForceCancellationTreeHook(request -> true);
                    var root = each.started(runtime, nested ? each.nested(new Children())
                            : each.bothWorkers(Restart.PERMANENT, 1), each.first, each.second);
                    each.first.only().ref.send("busy");
                    assertTrue(each.first.busy.await(10, TimeUnit.SECONDS));
                    beginEnding(root, cancel);
                    until(() -> !each.first.only().ref.isAlive(), "the child was told to end");
                    each.second.requireRetired(1); // it was not busy: torn down before the kill
                    assertTrue(root.forceCancel());
                    each.first.receiveMayEnd.countDown();
                    each.first.requireRetired(0);
                    assertTrue(root.awaitTermination(10, TimeUnit.SECONDS));
                } finally {
                    each.closeStore();
                }
            }
        }
    }

    /** The STOPs were queued while tear_down was still allowed, and run after the kill. */
    @Test
    void forceKillRevokesStopsThatWereAlreadyQueued() throws Exception {
        for (boolean nested : new boolean[] {false, true}) {
            for (boolean cancel : new boolean[] {false, true}) {
                ActorParentEndTearDownTest each = new ActorParentEndTearDownTest();
                QueuedStops stops = new QueuedStops();
                try (ActorRuntime runtime = runtime(stops)) {
                    runtime.setForceCancellationTreeHook(request -> true);
                    var root = each.started(runtime, nested ? each.nested(new Children())
                            : each.bothWorkers(Restart.PERMANENT, 1), each.first, each.second);
                    beginEnding(root, cancel);
                    assertTrue(each.first.only().ref.isAlive(), "its STOP is still queued");
                    assertTrue(root.forceCancel());
                    stops.runAll();
                    each.first.requireRetired(0);
                    each.second.requireRetired(0);
                    assertTrue(root.awaitTermination(10, TimeUnit.SECONDS));
                } finally {
                    each.closeStore();
                }
            }
        }
    }

    /**
     * The child's turn ends behind the kill's fence, which drops its tear_down turn.
     * A refused kill must give that turn back; a granted one must still retire the child.
     */
    @Test
    void aTurnThatEndsBehindTheFenceIsNotForgotten() throws Exception {
        for (boolean granted : new boolean[] {false, true}) {
            ActorParentEndTearDownTest each = new ActorParentEndTearDownTest();
            try (ActorRuntime runtime = runtime(null)) {
                var supervisor = each.started(runtime, each.bothWorkers(Restart.PERMANENT, 1),
                        each.first, each.second);
                each.first.only().ref.send("busy");
                assertTrue(each.first.busy.await(10, TimeUnit.SECONDS));
                supervisor.cancel();
                until(() -> !each.first.only().ref.isAlive(), "the child was told to end");
                runtime.setForceCancellationTreeHook(request -> {
                    each.first.receiveMayEnd.countDown();
                    try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return granted;
                });
                if (granted) assertTrue(supervisor.forceCancel());
                else assertThrows(IllegalStateException.class, supervisor::forceCancel);
                each.first.requireRetired(granted ? 0 : 1);
                assertTrue(supervisor.awaitTermination(10, TimeUnit.SECONDS));
            } finally {
                each.closeStore();
            }
        }
    }

    /** The inner supervisor is already ending when a fatal error ends the outer one. */
    @Test
    void aFatalErrorAboveAnEndingSupervisorRevokesItsChildren() throws Exception {
        Worker fatal = new Worker(image);
        Worker witness = new Worker(image); // the root ends it only after the ban is in place
        Children outer = new Children();
        try (ActorRuntime runtime = runtime(null)) {
            var root = started(runtime, SupervisorStrategy.supervisor(Mode.ONE_FOR_ONE, 1,
                    Duration.ofMinutes(1), List.of(
                            new ChildSpec<>("inner", ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(),
                                    Restart.PERMANENT, bothWorkers(Restart.PERMANENT, 1)),
                            source("fatal", fatal, Restart.PERMANENT),
                            source("witness", witness, Restart.PERMANENT)), outer),
                    first, second, fatal, witness);
            first.only().ref.send("busy");
            assertTrue(first.busy.await(10, TimeUnit.SECONDS));
            outer.current("inner").orElseThrow().cancel();
            until(() -> !first.only().ref.isAlive(), "the child was told to end");
            fatal.only().ref.send("link-error");
            until(() -> !witness.only().ref.isAlive(), "the fatal error ended the root's children");
            assertInstanceOf(SupervisorStrategy.FatalChildFailureException.class, root.failure().orElseThrow());
            first.receiveMayEnd.countDown();
            first.requireRetired(0);
            witness.requireRetired(0);
            assertTrue(root.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
