package dev.oreslang.runtime;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exact portable host corpus #922. No guest dispatch or scheduler certification. */
final class SharedSealedScalarLifecycleTest {
    private record Trace(String id, List<String> operations, List<String> expected) {}
    private static List<String> strings(JsonParser parser) throws IOException {
        assertEquals(JsonToken.START_ARRAY, parser.currentToken());
        List<String> result = new ArrayList<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            assertEquals(JsonToken.VALUE_STRING, parser.currentToken());
            result.add(parser.getText());
        }
        return List.copyOf(result);
    }
    private static Map<String, Trace> traces() throws IOException {
        Map<String, Trace> result = new LinkedHashMap<>();
        try (var p = new JsonFactory().createParser(Path.of(
                "contracts/sealed-scalar-lifecycle-traces-v1.json").toFile())) {
            assertEquals(JsonToken.START_OBJECT, p.nextToken());
            while (p.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                String field = p.currentName();
                p.nextToken();
                if (!field.equals("cases")) { p.skipChildren(); continue; }
                assertEquals(JsonToken.START_ARRAY, p.currentToken());
                while (p.nextToken() != JsonToken.END_ARRAY) {
                    assertEquals(JsonToken.START_OBJECT, p.currentToken());
                    String id = null;
                    List<String> ops = null, expected = null;
                    Set<String> seen = new HashSet<>();
                    while (p.nextToken() != JsonToken.END_OBJECT) {
                        assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                        String name = p.currentName();
                        assertTrue(seen.add(name), "duplicate trace field");
                        p.nextToken();
                        switch (name) {
                            case "id" -> { assertEquals(JsonToken.VALUE_STRING, p.currentToken()); id = p.getText(); }
                            case "operations" -> ops = strings(p);
                            case "expected" -> expected = strings(p);
                            default -> fail("unknown trace field " + name);
                        }
                    }
                    assertNotNull(id); assertNotNull(ops); assertNotNull(expected);
                    assertEquals(ops.size(), expected.size(), id);
                    assertNull(result.put(id, new Trace(id, ops, expected)), "duplicate case");
                }
            }
            assertNull(p.nextToken(), "unexpected trailing JSON");
        }
        assertEquals(Set.of("rw_readers", "writer_exclusion", "immutable_int_bool",
                "readonly_mutation", "stale_segment", "foreign_actor", "stop_revokes",
                "quiescence_waits_loan", "empty_stop_not_reclaim"), result.keySet());
        return result;
    }
    private static void receipt(Trace trace, List<String> actual, String profile) {
        assertEquals(trace.expected(), actual, trace.id());
        System.out.println("SHARED_SEALED_TRACE " + trace.id() + " " + profile
                + " PASS " + String.join(",", actual));
    }
    @Test void twoSegmentArbiterCorpus() throws IOException {
        var traces = traces();
        for (String id : List.of("rw_readers", "writer_exclusion")) {
            Trace trace = traces.get(id);
            List<String> actual = new ArrayList<>();
            Object[] owners = {new Object(), new Object()};
            ActorReadWriteLoans.Ticket[] loans = new ActorReadWriteLoans.Ticket[2];
            try (var gate = new ActorReadWriteLoans()) {
                for (String op : trace.operations()) {
                    int owner = op.charAt(op.length() - 1) - '0';
                    assertTrue(owner == 0 || owner == 1);
                    if (op.startsWith("release")) {
                        assertNotNull(loans[owner]);
                        loans[owner].close();
                        assertFalse(loans[owner].heldBy(owners[owner]));
                        loans[owner] = null;
                        actual.add("ALLOW");
                    } else {
                        assertTrue(op.startsWith("R") || op.startsWith("W"));
                        int before = gate.activeCount();
                        ActorReadWriteLoans.Ticket next = null;
                        try {
                            next = op.startsWith("W") ? gate.tryWrite(owners[owner])
                                    : gate.tryRead(owners[owner]);
                        } catch (IllegalStateException denied) {
                            assertNotNull(loans[owner], "unexpected arbiter denial");
                        }
                        if (next == null) {
                            assertEquals(before, gate.activeCount());
                            actual.add("DENY");
                        } else {
                            assertNull(loans[owner]);
                            loans[owner] = next;
                            assertTrue(next.heldBy(owners[owner]));
                            assertFalse(next.heldBy(owners[1-owner]));
                            assertEquals(op.startsWith("W"), next.writable());
                            actual.add("ALLOW");
                        }
                    }
                    assertEquals(Arrays.stream(loans).filter(Objects::nonNull).count(), gate.activeCount());
                }
                receipt(trace, actual, "HOST_ARBITER");
                for (var loan : loans) if (loan != null) loan.close();
                assertEquals(0, gate.activeCount());
            }
        }
    }
    private static final class RegionTrace {
        private final Trace trace;
        private final SealedActorStateRegion region;
        private final ActorRuntime foreignRuntime;
        private final List<String> actual = new ArrayList<>();
        private SealedActorStateRegion.LoanView stale;
        private int cursor;
        private long mutableValue;
        RegionTrace(Trace trace, SealedActorStateRegion region, ActorRuntime foreignRuntime) {
            this.trace = trace; this.region = region; this.foreignRuntime = foreignRuntime;
        }
        private void observeValues(SealedActorStateRegion.LoanView view) {
            assertEquals(mutableValue, view.readInt("count"));
            assertEquals(7L, view.readInt("seed"));
            assertTrue(view.readBool("ready"));
        }
        private String foreignRead(SealedActorStateRegion.LoanView view) {
            var reply = new CompletableFuture<String>();
            var other = foreignRuntime.<Integer>spawnShared(() -> (message, context) -> {
                try {
                    view.readInt("count");
                    reply.complete("ALLOW");
                } catch (SecurityException denied) {
                    reply.complete("DENY");
                } catch (Throwable failure) {
                    reply.completeExceptionally(failure);
                } finally { context.self().stop(); }
            });
            try {
                other.send(1);
                String result = reply.get(5, TimeUnit.SECONDS);
                assertTrue(other.awaitTermination(5, TimeUnit.SECONDS));
                return result;
            } catch (Exception failure) { throw new AssertionError("foreign actor did not finish", failure); }
        }
        void run(SealedActorStateRegion.LoanView view) {
            while (cursor < trace.operations().size()) {
                String op = trace.operations().get(cursor++);
                if (op.equals("R0") || op.equals("W0")) {
                    assertNull(view, "second active region view not supported in this profile");
                    int position = actual.size();
                    boolean[] entered = {false};
                    try {
                        java.util.function.Function<SealedActorStateRegion.LoanView, Object> callback = active -> {
                            entered[0] = true;
                            actual.add("ALLOW");
                            observeValues(active);
                            run(active);
                            stale = active;
                            return null;
                        };
                        if (op.equals("R0")) region.read(callback); else region.write(callback);
                    } catch (IllegalStateException denied) {
                        if (entered[0]) throw denied;
                        assertEquals(position, actual.size());
                        actual.add("DENY");
                    }
                    assertEquals(0, region.activeLoanCount(), "callback must release physical loan");
                    continue;
                }
                if (op.equals("release0")) {
                    assertNotNull(view);
                    // Actual release occurs on callback return. Observe after unwind.
                    actual.add("ALLOW");
                    return;
                }
                if (op.equals("observeReclaimed")) {
                    actual.add(region.isReclaimed() ? "TRUE" : "FALSE");
                    continue;
                }
                if (op.equals("stop")) {
                    region.sealOnStop(); assertTrue(region.isSealed()); actual.add("ALLOW"); continue;
                }
                if (op.equals("quiesce")) {
                    // Host notification only; not an assertion that the scheduler joined tasks.
                    region.close(); assertTrue(region.isSealed()); actual.add("ALLOW"); continue;
                }
                assertNotNull(view, op);
                String outcome = "ALLOW";
                long before = mutableValue;
                try {
                    switch (op) {
                        case "writeLetInt0" -> { view.writeInt("count", 1); mutableValue = 1; }
                        case "writeValInt0" -> view.writeInt("seed", 8);
                        case "writeValBool0" -> view.writeBool("ready", false);
                        case "readValInt0" -> assertEquals(7L, view.readInt("seed"));
                        case "readValBool0" -> assertTrue(view.readBool("ready"));
                        case "readCurrent0" -> assertEquals(mutableValue, view.readInt("count"));
                        case "readStale0" -> { assertNotNull(stale); stale.readInt("count"); }
                        case "readForeign0" -> outcome = foreignRead(view);
                        default -> fail("unsupported operation: " + op);
                    }
                } catch (IllegalStateException | SecurityException denied) { outcome = "DENY"; }
                if (outcome.equals("DENY")) assertEquals(before, mutableValue);
                if (!region.isSealed()) observeValues(view);
                actual.add(outcome);
            }
        }
    }
    private static void executeRegion(Trace trace) throws Exception {
        var program = Parser.parse("""
                define actor TraceCounter as
                  state { let int count = 0; val int seed = 7; val bool ready = true; }
                end
                """);
        var decl = (Ast.ClassDecl) program.modules().getFirst().declarations().getFirst();
        try (var store = new SharedCodeImageStore(); var runtime = new ActorRuntime();
             var foreignRuntime = new ActorRuntime()) {
            var code = store.publish("shared-sealed-corpus-" + trace.id(), program);
            var failure = new AtomicReference<Throwable>();
            var completed = new CountDownLatch(1);
            var executor = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return code; }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
                        String name, ActorRuntime.ActorContext<Object> ctx) {
                    return SealedActorStateRegion.allocateFromSealedDeclaration(decl);
                }
                @Override public void receiveActor(String name, ActorRuntime.ActorOwnedGuestState raw,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> ctx) {
                    try {
                        var region = (SealedActorStateRegion) raw;
                        var runner = new RegionTrace(trace, region, foreignRuntime);
                        runner.run(null);
                        assertEquals(trace.operations().size(), runner.cursor);
                        assertEquals(0, region.activeLoanCount());
                        receipt(trace, runner.actual, "HOST_REGION_NOTIFICATION");
                    } catch (Throwable error) { failure.set(error); }
                    finally { completed.countDown(); ctx.self().stop(); }
                }
            };
            var actor = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, executor, "TraceCounter");
            actor.send(1L);
            assertTrue(completed.await(10, TimeUnit.SECONDS), trace.id());
            assertTrue(actor.awaitTermination(10, TimeUnit.SECONDS), trace.id());
            assertNull(failure.get(), () -> trace.id() + ": " + failure.get());
        }
    }
    @Test void sixSingleSegmentRegionCases() throws Exception {
        var traces = traces();
        for (String id : List.of("immutable_int_bool", "readonly_mutation", "stale_segment",
                "foreign_actor", "quiescence_waits_loan", "empty_stop_not_reclaim")) {
            executeRegion(traces.get(id));
        }
        // R1 after STOP requires a second authenticated segment in the same region.
        // Do not simulate it via an unauthenticated thread or report a full pass.
        System.out.println("SHARED_SEALED_TRACE stop_revokes HOST_REGION UNSUPPORTED_SECOND_SEGMENT");
    }
}
