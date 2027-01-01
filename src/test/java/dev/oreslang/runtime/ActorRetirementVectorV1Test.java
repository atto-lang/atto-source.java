package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.SupervisorStrategy.ChildSpec;
import dev.oreslang.runtime.SupervisorStrategy.Children;
import dev.oreslang.runtime.SupervisorStrategy.Mode;
import dev.oreslang.runtime.SupervisorStrategy.Restart;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * Replays the shared actor retirement traces (atto-spec
 * conformance/actor-incarnation-retirement-v1.json) on the real ActorRuntime,
 * under a real supervisor.
 *
 * <p>Each trace ends CONFORMS, or GAP at the first step this runtime cannot do.
 * {@link #EXPECTED} records today's result, so a regression fails the test and
 * so does a closed gap: update the table when one closes. A GAP is not a pass.</p>
 *
 * <p>The runtime does the reaper's steps in one finalization. They are checked
 * here by their effects; their order inside that finalization is not observed.</p>
 */
@Timeout(60)
final class ActorRetirementVectorV1Test {
    private static final String RESOURCE = "/conformance/actor-incarnation-retirement-v1.json";
    private static final String SHA256 = "a9c0d5b38a15534951bd4e36b647f9c1b3243f9abb83166949a9a42a6d73528d";
    private static final Duration RETIREMENT_LIMIT = Duration.ofMillis(100);
    /** How long something that must not happen is given to happen. */
    private static final long ABSENCE_MILLIS = 400;

    private static final String CONFORMS = "CONFORMS";
    private static final Map<String, String> EXPECTED = new LinkedHashMap<>();
    static {
        EXPECTED.put("clean-stop-retires", CONFORMS);
        EXPECTED.put("panic-retires-from-ledger", CONFORMS);
        EXPECTED.put("pinned-deadline-quarantines-then-retires", CONFORMS);
        EXPECTED.put("restart-beside-quarantined-predecessor", CONFORMS);
        EXPECTED.put("restart-waits-for-physical-under-tight-budget", CONFORMS);
        EXPECTED.put("queued-mail-carries-over", CONFORMS);
        EXPECTED.put("queued-mail-abandoned-at-end", CONFORMS);
        EXPECTED.put("dead-supervisor-subtree-retires", "GAP at begin tear_down 0.0");
        EXPECTED.put("negative-reaper-reads-heap", CONFORMS);
        EXPECTED.put("negative-double-release", CONFORMS);
        EXPECTED.put("negative-guest-after-panic", CONFORMS);
        EXPECTED.put("negative-refund-before-quiescence", CONFORMS);
        EXPECTED.put("negative-timeout-frees-pinned", CONFORMS);
        EXPECTED.put("negative-notice-before-cleanup", CONFORMS);
        EXPECTED.put("negative-mail-dropped-at-retirement", CONFORMS);
        EXPECTED.put("negative-restart-ignores-retiring-charge", CONFORMS);
        EXPECTED.put("negative-subtree-needs-supervisor", CONFORMS);
    }

    private record Trace(String id, String kind, int budget, List<String> actions) { }

    /** The runtime did not do what the trace step describes. */
    private static final class Gap extends Exception {
        Gap(String reason) { super(reason); }
    }

    private static byte[] vectorBytes() throws IOException {
        try (var in = ActorRetirementVectorV1Test.class.getResourceAsStream(RESOURCE)) {
            return in.readAllBytes();
        }
    }

    private static List<Trace> traces() throws IOException {
        List<Trace> traces = new ArrayList<>();
        try (JsonParser json = new JsonFactory().createParser(vectorBytes())) {
            while (json.nextToken() != null) {
                if (json.currentToken() != JsonToken.FIELD_NAME || !"vectors".equals(json.currentName())) continue;
                json.nextToken();
                while (json.nextToken() == JsonToken.START_OBJECT) traces.add(trace(json));
            }
        }
        return traces;
    }

    private static Trace trace(JsonParser json) throws IOException {
        String id = null;
        String kind = null;
        int budget = 0;
        List<String> actions = new ArrayList<>();
        while (json.nextToken() != JsonToken.END_OBJECT) {
            String field = json.currentName();
            json.nextToken();
            switch (field) {
                case "id" -> id = json.getText();
                case "kind" -> kind = json.getText();
                case "budget" -> budget = json.getIntValue();
                case "actions" -> {
                    while (json.nextToken() != JsonToken.END_ARRAY) actions.add(json.getText());
                }
                default -> json.skipChildren();
            }
        }
        return new Trace(id, kind, budget, List.copyOf(actions));
    }

    @Test
    void theVectorIsThePinnedCopyAndEveryTraceHasARecordedResult() throws Exception {
        assertEquals(SHA256, HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(vectorBytes())));
        assertEquals(List.copyOf(EXPECTED.keySet()), traces().stream().map(Trace::id).toList());
    }

    @TestFactory
    Stream<DynamicTest> traceMatchesItsRecordedResult() throws IOException {
        return traces().stream().map(trace -> DynamicTest.dynamicTest(trace.id(), () -> {
            String result = replay(trace);
            System.out.println("retirement-v1 | " + trace.id() + " | " + trace.kind() + " | " + result);
            String verdict = result.contains(": ") ? result.substring(0, result.indexOf(": ")) : result;
            assertEquals(EXPECTED.get(trace.id()), verdict, result);
        }));
    }

    /**
     * The rest of dead-supervisor-subtree-retires: tear_down is skipped, but the
     * runtime still releases everything the children held. Not a replay.
     */
    @Test
    void aDeadSupervisorsChildrenStillReleaseWhatTheyHeld() throws Exception {
        try (Fixture fixture = new Fixture(new Trace("no-tear-down", "must_complete", 2, List.of()))) {
            fixture.perform("acquire resource 0.0");
            fixture.perform("acquire resource 1.0");
            fixture.perform("supervisor dies");
            fixture.requireEverythingRetired(); // one release each, memory returned
        }
    }

    private static String replay(Trace trace) throws Exception {
        try (Fixture fixture = new Fixture(trace)) {
            boolean refuseLast = trace.kind().equals("refuse_last");
            int performed = trace.actions().size() - (refuseLast ? 1 : 0);
            String step = null;
            try {
                for (int i = 0; i < performed; i++) {
                    step = trace.actions().get(i);
                    fixture.perform(step);
                }
                if (refuseLast) {
                    step = trace.actions().get(performed);
                    fixture.requireRefused(step);
                } else {
                    step = "expected outcome";
                    fixture.requireOutcome();
                }
                return CONFORMS;
            } catch (Gap gap) {
                return "GAP at " + step + ": " + gap.getMessage();
            }
        }
    }

    private static boolean within(long millis, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) return false;
            Thread.sleep(1);
        }
        return true;
    }

    private static void need(boolean condition, String otherwise) throws Gap {
        if (!condition) throw new Gap(otherwise);
    }

    /** An external resource. The actor's private memory slice holds the only entry for it. */
    private static final class Resource implements AutoCloseable {
        private final Incarnation owner;
        private final AtomicInteger releases = new AtomicInteger();
        private volatile boolean heapClosedAtRelease;
        private volatile boolean releasedInTearDown;

        Resource(Incarnation owner) { this.owner = owner; }

        @Override
        public void close() {
            heapClosedAtRelease = owner.heap.closed();
            releasedInTearDown = owner.inTearDown;
            releases.incrementAndGet();
        }
    }

    private static final class Incarnation implements ActorRuntime.ActorOwnedGuestState {
        private final ActorRuntime.ActorRef<Object> ref;
        private final ActorNativeArena heap;
        private final ActorRuntime.ActorMemorySlice slice;
        private final List<Object> received = new CopyOnWriteArrayList<>();
        private final AtomicInteger tearDowns = new AtomicInteger();
        private final CountDownLatch held = new CountDownLatch(1);
        private final CountDownLatch letGo = new CountDownLatch(1);
        private volatile boolean inTearDown;
        private volatile boolean tearDownFinished;
        private volatile ActorOwnedGraphArena<Resource> graph;
        private volatile Resource resource;
        private ActorPhysicalRetirementRegistry.Receipt pin;

        Incarnation(ActorRuntime.ActorContext<Object> context) {
            ref = context.self();
            heap = context.heap();
            slice = context.privateMemory().orElseThrow();
            slice.reserveHeap(4096); // a charge that only retirement returns
        }

        @Override
        public ActorRuntime.ActorId ownerActorId() { return ref.id(); }

        boolean retired() throws InterruptedException {
            return ref.awaitTermination(0, TimeUnit.NANOSECONDS);
        }

        boolean memoryHeld(long charged) {
            return !heap.closed() && !slice.closed() && slice.usedBytes() == charged;
        }
    }

    /** The guest side of one slot: every incarnation the supervisor starts there. */
    private static final class Worker implements ActorRuntime.ActorCodeExecutor {
        private final SharedCodeImageStore.CodeImage image;
        private final List<Incarnation> incarnations = new CopyOnWriteArrayList<>();

        Worker(SharedCodeImageStore.CodeImage image) { this.image = image; }

        @Override
        public SharedCodeImageStore.CodeImage codeImage() { return image; }

        @Override
        public ActorRuntime.ActorOwnedGuestState initializeActor(
                String type, ActorRuntime.ActorContext<Object> context) {
            Incarnation incarnation = new Incarnation(context);
            incarnations.add(incarnation);
            return incarnation;
        }

        @Override
        public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                ActorRuntime.ActorInboxMail<Object> mail,
                ActorRuntime.ActorContext<Object> context) throws Exception {
            Incarnation self = (Incarnation) state;
            self.received.add(mail.value());
            switch ((String) mail.value()) {
                case "acquire" -> {
                    self.resource = new Resource(self);
                    ActorOwnedGraphArena<Resource> graph = self.slice.newGraphArena(1, 1);
                    graph.add(() -> self.resource);
                    self.graph = graph;
                }
                case "hold" -> {
                    self.held.countDown();
                    if (!self.letGo.await(20, TimeUnit.SECONDS)) throw new AssertionError("never let go");
                    throw new IllegalStateException("panic");
                }
                case "panic" -> throw new IllegalStateException("panic");
                default -> { }
            }
        }

        @Override
        public void tearDownActor(String type, ActorRuntime.ActorOwnedGuestState state,
                ActorRuntime.ActorContext<Object> context) {
            Incarnation self = (Incarnation) state;
            self.tearDowns.incrementAndGet();
            self.inTearDown = true;
            if (self.graph != null) self.graph.close(); // drop glue
            self.inTearDown = false;
            self.tearDownFinished = true;
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final Trace trace;
        private final SharedCodeImageStore store = new SharedCodeImageStore();
        private final ActorRuntime runtime;
        private final Children children = new Children();
        private final Worker[] workers = new Worker[2];
        private final ActorRuntime.ActorRef<String> supervisor;
        private final CountDownLatch cleanupEntered = new CountDownLatch(1);
        private final CountDownLatch cleanupMayFinish = new CountDownLatch(1);

        Fixture(Trace trace) throws Exception {
            this.trace = trace;
            // The model's budget counts incarnations. The supervisor takes one more slot.
            runtime = new ActorRuntime(IsolatePolicy.developer(),
                    new ActorRuntime.DispatcherConfig(2, 2, 64, trace.budget() + 1));
            var image = store.publish("retirement/worker.at",
                    Parser.parse("pub routine main(): void { return; }"));
            boolean restarts = trace.actions().contains("supervisor restarts slot 0");
            List<ChildSpec<?>> specs = new ArrayList<>();
            for (int slot = 0; slot < workers.length; slot++) {
                workers[slot] = new Worker(image);
                specs.add(ChildSpec.source(Integer.toString(slot), ActorRuntime.ActorKind.PRIVATE,
                        IsolatePolicy.developer(), restarts ? Restart.PERMANENT : Restart.TEMPORARY,
                        workers[slot], "Worker"));
            }
            // These traces act between a crash and its notice, so cleanup is held open
            // there and its limit must not pass.
            boolean holdsCleanup = trace.id().equals("negative-notice-before-cleanup")
                    || trace.id().equals("negative-mail-dropped-at-retirement")
                    || trace.id().equals("negative-subtree-needs-supervisor");
            supervisor = runtime.spawnShared(SupervisorStrategy.<String>supervisor(Mode.ONE_FOR_ONE, 5,
                    Duration.ofMinutes(1), specs, children,
                    holdsCleanup ? Duration.ofSeconds(30) : RETIREMENT_LIMIT));
            supervisor.ready().get(5, TimeUnit.SECONDS);
            if (holdsCleanup) {
                runtime.setActorExitHook(domain -> {
                    cleanupEntered.countDown();
                    try {
                        cleanupMayFinish.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            for (int slot = 0; slot < workers.length; slot++) {
                int each = slot;
                assertTrue(within(5_000, () -> workers[each].incarnations.size() == 1), "worker started");
            }
        }

        private Incarnation incarnation(String label) {
            String[] parts = label.split("\\.");
            return workers[Integer.parseInt(parts[0])].incarnations.get(Integer.parseInt(parts[1]));
        }

        private long notices() { return runtime.supervisionStatsFor(supervisor).published(); }

        void perform(String step) throws Exception {
            int space = step.lastIndexOf(' ');
            String action = step.substring(0, space);
            String target = step.substring(space + 1);
            switch (action) {
                case "supervisor" -> supervisor.cancel(); // "supervisor dies"
                case "send to instance" -> send(Integer.parseInt(target));
                case "supervisor restarts slot" -> restarted(Integer.parseInt(target));
                case "supervisor ends instance" -> ended(target);
                default -> perform(action, incarnation(target));
            }
        }

        private void perform(String action, Incarnation actor) throws Exception {
            switch (action) {
                case "acquire resource" -> {
                    actor.ref.send("acquire");
                    assertTrue(within(5_000, () -> actor.graph != null && actor.graph.size() == 1), "acquired");
                }
                case "take pin" -> actor.pin = runtime.registerHostPhysicalResource(
                        actor.ref, ActorPhysicalRetirementRegistry.Kind.FFI);
                case "external pin release" ->
                        need(runtime.settleHostPhysicalResource(actor.ref, actor.pin, null), "pin not settled");
                case "panic" -> {
                    if (actor.held.getCount() == 0) actor.letGo.countDown();
                    else actor.ref.send("panic");
                    assertTrue(within(5_000, () -> !actor.ref.isAlive()), "panicked");
                }
                case "supervisor stops" -> actor.ref.stop();
                case "runtime cascade stops" ->
                        need(within(5_000, () -> !actor.ref.isAlive()), "the child outlived its supervisor");
                case "begin tear_down" -> {
                    if (actor.pin == null) actor.ref.awaitTermination(5, TimeUnit.SECONDS);
                    need(actor.tearDowns.get() == 1, "retired=" + actor.retired()
                            + " but tear_down ran " + actor.tearDowns.get() + " times");
                }
                case "drop glue releases resource" -> need(releases(actor) == 1, "drop glue did not release it");
                case "finish tear_down" -> need(actor.tearDownFinished, "tear_down did not finish");
                case "reaper fences" -> need(refusesMail(actor), "the dead incarnation still accepts mail");
                case "reaper revokes" -> need(refusesResources(actor), "the dead incarnation can still acquire");
                case "reaper detaches mailbox" -> {
                    int before = actor.received.size();
                    Thread.sleep(20);
                    need(actor.received.size() == before, "the dead incarnation still receives");
                }
                case "reaper releases ledger entry" -> {
                    need(within(5_000, () -> releases(actor) == 1), "the runtime did not release it");
                    need(actor.tearDowns.get() == 0, "guest tear_down released it");
                }
                case "reaper physically retires" -> requireRetired(actor);
                case "runtime publishes complete notice" -> {
                    need(within(5_000, () -> notices() == 1), "no notice");
                    need(actor.heap.closed() && actor.slice.closed(), "notice before the memory was released");
                }
                case "deadline quarantines and publishes cleanup_incomplete" -> {
                    long charged = actor.slice.usedBytes();
                    need(within(5_000, () -> children.incompleteCleanups() == 1),
                            "the supervisor is not told about a crashed child while it is pinned");
                    need(!actor.retired() && charged > 0 && actor.memoryHeld(charged),
                            "the deadline released pinned memory");
                }
                default -> throw new AssertionError("unmapped action: " + action);
            }
        }

        private static int releases(Incarnation actor) {
            return actor.graph == null || !actor.graph.fullyClosed() ? 0 : actor.resource.releases.get();
        }

        private static boolean refusesMail(Incarnation actor) {
            try {
                actor.ref.send("late");
                return false;
            } catch (ActorRuntime.ActorTerminatedException | ActorRuntime.ActorSealedException refused) {
                return true;
            }
        }

        private boolean refusesResources(Incarnation actor) {
            try {
                runtime.registerHostPhysicalResource(actor.ref, ActorPhysicalRetirementRegistry.Kind.OTHER);
                return false;
            } catch (ActorRuntime.ActorTerminatedException refused) {
                return true;
            }
        }

        private void requireRetired(Incarnation actor) throws Exception {
            need(actor.ref.awaitTermination(5, TimeUnit.SECONDS), "not physically retired");
            need(actor.heap.closed() && actor.slice.closed() && actor.slice.usedBytes() == 0,
                    "retired with memory still charged");
            if (actor.graph != null) {
                assertEquals(1, releases(actor), "resource releases");
                assertEquals(actor.tearDowns.get() == 1, actor.resource.releasedInTearDown, "who released it");
            }
        }

        void requireEverythingRetired() throws Exception {
            for (Worker worker : workers) {
                for (Incarnation each : worker.incarnations) requireRetired(each);
            }
        }

        private ActorRuntime.ActorInstance<Object> instance(int slot) {
            return children.instance(Integer.toString(slot), Object.class).orElseThrow();
        }

        /** Sends one message that cannot start before the crash. */
        private void send(int slot) throws Exception {
            Incarnation latest = workers[slot].incarnations.getLast();
            if (latest.ref.isAlive()) {
                latest.ref.send("hold"); // keeps the next message queued until the panic
                assertTrue(latest.held.await(5, TimeUnit.SECONDS), "held");
            }
            try {
                instance(slot).send("job");
            } catch (ActorRuntime.ActorTerminatedException refused) {
                throw new Gap("the instance has no address between incarnations: "
                        + refused.getClass().getSimpleName());
            }
        }

        /** The instance is over, and says what became of the mail it had accepted. */
        private void requireAbandoned(int slot) throws Exception {
            var instance = instance(slot);
            need(within(5_000, instance::ended), "the instance did not end");
            need(!workers[slot].incarnations.getLast().received.contains("job"), "delivered to the crashed actor");
            need(instance.abandonedMail() == 1 && instance.heldMail() == 0,
                    "queued mail was dropped and not reported; abandoned=" + instance.abandonedMail());
            try {
                instance.send("late");
                throw new Gap("an ended instance still accepts mail");
            } catch (ActorRuntime.ActorTerminatedException refused) {
                // as required
            }
        }

        private void restarted(int slot) throws Exception {
            need(within(5_000, () -> workers[slot].incarnations.size() == 2), "no successor");
            Incarnation successor = workers[slot].incarnations.get(1);
            need(successor.heap != workers[slot].incarnations.get(0).heap, "the successor reused the heap");
            need(successor.ref.isAlive(), "the successor is not running");
            Incarnation sibling = workers[1 - slot].incarnations.getLast();
            need(sibling.ref.isAlive() && workers[1 - slot].incarnations.size() == 1, "the sibling was disturbed");
        }

        private void ended(String slot) throws Exception {
            need(within(5_000, () -> children.current(slot).isEmpty()), "the instance did not end");
            assertEquals(1, children.starts(slot), "ended, not restarted");
        }

        void requireOutcome() throws Exception {
            if (trace.kind().equals("must_complete")) {
                cleanupMayFinish.countDown();
                requireEverythingRetired();
                requireAbandoned(0);
                requireAbandoned(1);
                need(children.abandonedMail() == 2, "the supervisor's record of the loss");
                return;
            }
            if (!trace.actions().contains("send to instance 0")) return; // checked step by step
            Worker worker = workers[0];
            if (trace.actions().contains("supervisor restarts slot 0")) {
                Incarnation successor = worker.incarnations.get(1);
                successor.ref.send("probe"); // would arrive after any mail that carried over
                assertTrue(within(5_000, () -> successor.received.contains("probe")), "probe");
                need(successor.received.equals(List.of("job", "probe")),
                        "the queued message was lost; the successor received " + successor.received);
            } else {
                requireAbandoned(0);
                need(children.abandonedMail() == 1, "the supervisor's record of the loss");
            }
        }

        void requireRefused(String step) throws Exception {
            int space = step.lastIndexOf(' ');
            if (step.equals("supervisor restarts slot 0")) {
                need(!within(ABSENCE_MILLIS, () -> workers[0].incarnations.size() > 1),
                        "a successor started while the predecessor's memory was still charged");
                return;
            }
            Incarnation actor = incarnation(step.substring(space + 1));
            switch (step.substring(0, space)) {
                case "reaper releases resource via heap walk" -> {
                    requireRetired(actor);
                    need(actor.resource.heapClosedAtRelease, "released while the crashed heap was still readable");
                }
                case "reaper re-releases ledger entry" -> {
                    requireRetired(actor);
                    long charged = runtime.privateMemoryBytes();
                    actor.graph.retireFromActor();
                    actor.slice.close();
                    need(releases(actor) == 1, "released " + releases(actor) + " times");
                    need(runtime.privateMemoryBytes() == charged, "refunded twice");
                }
                case "guest on_drop after panic" -> {
                    requireRetired(actor);
                    need(actor.tearDowns.get() == 0, "tear_down ran after the panic");
                    need(!actor.resource.releasedInTearDown, "guest code released the resource");
                }
                case "reaper physically retires" -> {
                    long charged = actor.slice.usedBytes();
                    need(!actor.ref.awaitTermination(ABSENCE_MILLIS, TimeUnit.MILLISECONDS), "retired while pinned");
                    need(charged > 0 && actor.memoryHeld(charged), "memory released while pinned");
                }
                case "deadline frees pinned memory" -> {
                    long charged = actor.slice.usedBytes();
                    boolean timedOut = false;
                    try {
                        actor.ref.stop();
                    } catch (IllegalStateException deadline) {
                        timedOut = deadline.getMessage().contains("stop deadline");
                    }
                    assertTrue(timedOut, "the stop deadline must have passed");
                    need(!actor.retired() && charged > 0 && actor.memoryHeld(charged),
                            "the deadline released pinned memory");
                }
                case "runtime publishes complete notice" -> {
                    assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS), "cleanup started");
                    need(!within(ABSENCE_MILLIS, () -> notices() != 0), "notice before cleanup finished");
                    cleanupMayFinish.countDown();
                    need(within(5_000, () -> notices() == 1), "no notice after cleanup");
                }
                case "reaper detaches mailbox and drops queued mail" -> {
                    // Mailbox detached, supervisor not yet told: the message must still be there.
                    need(instance(0).heldMail() == 1 && instance(0).abandonedMail() == 0,
                            "queued mail was not held for the restart decision");
                    cleanupMayFinish.countDown();
                    requireRetired(actor);
                    requireAbandoned(0);
                }
                default -> throw new AssertionError("map this refusal onto the runtime: " + step);
            }
        }

        @Override
        public void close() throws Exception {
            cleanupMayFinish.countDown();
            for (Worker worker : workers) {
                for (Incarnation each : worker.incarnations) {
                    each.letGo.countDown();
                    if (each.pin != null) runtime.settleHostPhysicalResource(each.ref, each.pin, null);
                }
            }
            runtime.close();
            store.close();
        }
    }
}
