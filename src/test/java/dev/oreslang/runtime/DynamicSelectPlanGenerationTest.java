package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

/**
 * A dynamic plan caches case descriptors, not registrations. Tests exercise the
 * heterogeneous Future/Channel runtime and current pending-admission quotas.
 */
final class DynamicSelectPlanGenerationTest {
    @Test
    void unstableKeysRejectBeforeHashOrEqualsAndPreservePendingSnapshot() {
        var channel = new ChannelRuntime.Channel<Integer>(1);
        var plan = new ChannelRuntime.DynamicSelectPlan<Object>();
        plan.put("stable", ChannelRuntime.read(channel));
        var original = plan.selectSetSnapshot();
        var pending = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        Object hostile = new Object() {
            @Override public int hashCode() {
                throw new AssertionError("untrusted hashCode executed");
            }
            @Override public boolean equals(Object other) {
                throw new AssertionError("untrusted equals executed");
            }
        };
        assertThrows(IllegalArgumentException.class,
                () -> plan.put(hostile, ChannelRuntime.read(channel)));
        assertThrows(IllegalArgumentException.class, () -> plan.remove(hostile));
        assertThrows(IllegalArgumentException.class,
                () -> plan.put(new StringBuilder("mutable"), ChannelRuntime.read(channel)));
        assertEquals(1L, plan.version());
        assertEquals(1, plan.size());
        assertSame(original, plan.selectSetSnapshot());
        assertTrue(channel.tryWrite(42));
        var winner = pending.join();
        assertEquals("stable", winner.key());
        assertEquals(1L, winner.version());
        assertEquals(42, winner.selection().value());
        assertEquals(0, channel.pendingRegistrations());
    }

    @Test
    void immutableScalarKeysPreserveReplacementAndLogicalSymbolIdentity() {
        var channel = new ChannelRuntime.Channel<Integer>(1);
        var plan = new ChannelRuntime.DynamicSelectPlan<Object>();
        var key = OresSymbol.process("inbox");
        plan.put(key, ChannelRuntime.read(channel));
        plan.put(OresSymbol.process("inbox"), ChannelRuntime.read(channel));
        assertEquals(1, plan.size());
        assertEquals(2L, plan.version());
        assertTrue(channel.tryWrite(42));
        assertEquals(key, plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR)
                .orElseThrow().key());
        assertTrue(plan.remove(OresSymbol.process("inbox")));
        assertEquals(3L, plan.version());
    }

    @Test
    void overlappingPendingFairSelectionsUseLatestCommittedGenerationCredit() {
        var producer = new OresFuture<Integer>();
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("a", ChannelRuntime.await(producer));
        plan.put("b", ChannelRuntime.await(producer));
        var first = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        var second = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        assertFalse(first.isDone());
        assertFalse(second.isDone());
        assertTrue(producer.completeFromRuntime(42));
        assertEquals("a", first.join().key());
        assertEquals("b", second.join().key());
        assertEquals(2L, first.join().version());
        assertEquals(2L, second.join().version());
        assertEquals(0, producer.pendingRuntimeWaiterCount());
    }

    @Test
    void retiredGenerationFairCreditNeverRotatesReplacementPlan() {
        var producer = new OresFuture<Integer>();
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("a", ChannelRuntime.await(producer));
        plan.put("b", ChannelRuntime.await(producer));
        var first = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        var second = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        var third = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        var left = new ChannelRuntime.Channel<Integer>(1);
        var right = new ChannelRuntime.Channel<Integer>(1);
        plan.put("a", ChannelRuntime.read(left));
        plan.put("b", ChannelRuntime.read(right));
        assertTrue(producer.completeFromRuntime(42));
        assertEquals("a", first.join().key());
        assertEquals("b", second.join().key());
        assertEquals("a", third.join().key());
        assertEquals(0, producer.pendingRuntimeWaiterCount());
        assertTrue(left.tryWrite(10));
        assertTrue(right.tryWrite(20));
        var fresh = plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR).orElseThrow();
        assertEquals("a", fresh.key());
        assertEquals(4L, fresh.version());
        assertEquals(10, fresh.selection().value());
        assertEquals(20, right.tryRead().orElseThrow());
    }

    @Test
    void reusableWritesRejectSubclassPayloadsBeforeGenerationPublication() {
        var channel = new ChannelRuntime.Channel<java.math.BigInteger>(1);
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("write", ChannelRuntime.write(channel, java.math.BigInteger.ONE));
        var original = plan.selectSetSnapshot();
        var hostile = new java.math.BigInteger("7") {
            @Override public int hashCode() {
                throw new AssertionError("subclass callback executed");
            }
        };
        assertThrows(IllegalArgumentException.class,
                () -> plan.put("write", ChannelRuntime.write(channel, hostile)));
        assertThrows(IllegalArgumentException.class,
                () -> ChannelRuntime.SelectPlan.of(ChannelRuntime.write(channel, hostile)));
        assertEquals(1L, plan.version());
        assertSame(original, plan.selectSetSnapshot());
        assertTrue(plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR).isPresent());
        assertEquals(java.math.BigInteger.ONE, channel.tryRead().orElseThrow());
    }

    @Test
    void repeatedLoopSelectionsReuseTheDescriptorButNotWinnerOrWaiters() {
        var channel = new ChannelRuntime.Channel<Integer>(1);
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("inbox", ChannelRuntime.read(channel));
        var descriptor = plan.selectSetSnapshot();

        for (int i = 0; i < 2048; i++) {
            assertTrue(channel.tryWrite(i));
            var result = plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR).orElseThrow();
            assertEquals("inbox", result.key());
            assertEquals(1L, result.version());
            assertEquals(i, result.selection().value());
            assertSame(descriptor, plan.selectSetSnapshot());
            assertEquals(0, channel.pendingRegistrations());
        }
    }

    @Test
    void pendingFutureKeepsOriginalKeyGenerationAndDetachesAfterReplacement() {
        var producer = new OresFuture<Integer>();
        var channel = new ChannelRuntime.Channel<Integer>(1);
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("old", ChannelRuntime.await(producer));
        plan.put("other", ChannelRuntime.read(channel));
        var original = plan.selectSetSnapshot();
        var pending = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.PRIORITY);
        assertFalse(pending.isDone());
        assertEquals(1, producer.pendingRuntimeWaiterCount());

        assertTrue(plan.remove("old"));
        plan.put("other", ChannelRuntime.read(channel));
        assertNotSame(original, plan.selectSetSnapshot());
        assertTrue(producer.completeFromRuntime(42));

        var resolved = pending.join();
        assertEquals("old", resolved.key());
        assertEquals(2L, resolved.version());
        assertEquals(0, resolved.selection().index());
        assertEquals(42, resolved.selection().value());
        assertEquals(0, producer.pendingRuntimeWaiterCount());
        assertEquals(0, channel.pendingRegistrations());
    }

    @Test
    void canceledPlanSelectionDetachesFutureAndChannelWithoutCancelingProducer() {
        var producer = new OresFuture<Integer>();
        var channel = new ChannelRuntime.Channel<Integer>(1);
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("future", ChannelRuntime.await(producer));
        plan.put("channel", ChannelRuntime.read(channel));
        var pending = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        assertFalse(pending.isDone());
        assertTrue(pending.cancel(false));
        assertThrows(CancellationException.class, pending::join);

        assertEquals(0, producer.pendingRuntimeWaiterCount());
        assertEquals(0, channel.pendingRegistrations());
        assertFalse(producer.isDone());
        assertTrue(channel.tryWrite(9));
        assertEquals(9, channel.tryRead().orElseThrow());
    }

    @Test
    void defaultArmsMustNotAdvanceReusableFairnessCredit() {
        var first = new ChannelRuntime.Channel<Integer>(1);
        var second = new ChannelRuntime.Channel<Integer>(1);
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("first", ChannelRuntime.read(first));
        plan.put("default", ChannelRuntime.defaultCase());
        plan.put("second", ChannelRuntime.read(second));

        for (int i = 0; i < 16; i++) {
            var fallback = plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR).orElseThrow();
            assertEquals("default", fallback.key());
        }
        assertTrue(first.tryWrite(1));
        assertTrue(second.tryWrite(2));
        assertEquals("first", plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR)
                .orElseThrow().key());
        assertEquals("second", plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR)
                .orElseThrow().key());
    }

    @Test
    void duplicateDefaultAndArmQuotaRejectWithoutVersionOrSnapshotMutation() {
        var plan = new ChannelRuntime.DynamicSelectPlan<Integer>();
        plan.put(0, ChannelRuntime.defaultCase());
        var original = plan.selectSetSnapshot();
        long version = plan.version();
        assertThrows(IllegalArgumentException.class,
                () -> plan.put(1, ChannelRuntime.defaultCase()));
        assertEquals(version, plan.version());
        assertSame(original, plan.selectSetSnapshot());

        var channel = new ChannelRuntime.Channel<Integer>(1);
        for (int i = 1; i < ChannelRuntime.MAX_SELECT_CASES; i++) {
            plan.put(i, ChannelRuntime.read(channel));
        }
        assertEquals(ChannelRuntime.MAX_SELECT_CASES, plan.size());
        long fullVersion = plan.version();
        var fullSnapshot = plan.selectSetSnapshot();
        assertThrows(ChannelRuntime.SelectAdmissionException.class,
                () -> plan.put(ChannelRuntime.MAX_SELECT_CASES, ChannelRuntime.read(channel)));
        assertEquals(fullVersion, plan.version());
        assertEquals(ChannelRuntime.MAX_SELECT_CASES, plan.size());
        assertSame(fullSnapshot, plan.selectSetSnapshot());
        // Replacements at capacity do not increase the pending-arm budget.
        plan.put(1, ChannelRuntime.read(channel));
        assertEquals(ChannelRuntime.MAX_SELECT_CASES, plan.size());
    }

    @Test
    void emptyDynamicPlanIsNotSelectableAndMissingRemovalDoesNotBumpVersion() {
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        assertThrows(IllegalStateException.class, plan::selectSetSnapshot);
        assertFalse(plan.remove("missing"));
        assertEquals(0L, plan.version());
    }

    @Test
    void futureOnlyPlanRetainsHeterogeneousSelectableSemantics() {
        var producer = new OresFuture<String>();
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("producer", ChannelRuntime.await(producer));
        assertSame(plan.selectSetSnapshot(), plan.selectSetSnapshot());
        var pending = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        assertEquals(1, producer.pendingRuntimeWaiterCount());
        assertTrue(producer.completeFromRuntime("ready"));
        assertEquals("producer", pending.join().key());
        assertEquals(ChannelRuntime.SelectOperation.FUTURE,
                pending.join().selection().operation());
        assertEquals("ready", pending.join().selection().value());
        assertEquals(0, producer.pendingRuntimeWaiterCount());
    }

    @Test
    void threeRetiredGenerationsCancelIndependentlyAndPreserveFreshFairCredit() {
        for (int round = 0; round < 128; round++) {
            var plan = new ChannelRuntime.DynamicSelectPlan<String>();
            var a = new OresFuture<Integer>();
            var b = new OresFuture<Integer>();
            var c = new OresFuture<Integer>();
            plan.put("a", ChannelRuntime.await(a));
            plan.put("b", ChannelRuntime.await(a));
            var old1 = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
            var old2 = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
            plan.put("a", ChannelRuntime.await(b));
            plan.put("b", ChannelRuntime.await(b));
            var mid1 = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
            var mid2 = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
            plan.put("a", ChannelRuntime.await(c));
            plan.put("b", ChannelRuntime.await(c));
            var recent1 = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
            var recent2 = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
            var left = new ChannelRuntime.Channel<Integer>(1);
            var right = new ChannelRuntime.Channel<Integer>(1);
            plan.put("a", ChannelRuntime.read(left));
            plan.put("b", ChannelRuntime.read(right));
            assertTrue(mid1.cancel(false));
            assertThrows(CancellationException.class, mid1::join);
            assertTrue(c.completeFromRuntime(30));
            assertTrue(a.completeFromRuntime(10));
            assertTrue(b.completeFromRuntime(20));
            assertEquals("a", old1.join().key());
            assertEquals("b", old2.join().key());
            assertEquals(2L, old1.join().version());
            assertEquals("a", mid2.join().key());
            assertEquals(4L, mid2.join().version());
            assertEquals("a", recent1.join().key());
            assertEquals("b", recent2.join().key());
            assertEquals(6L, recent2.join().version());
            assertEquals(0, a.pendingRuntimeWaiterCount());
            assertEquals(0, b.pendingRuntimeWaiterCount());
            assertEquals(0, c.pendingRuntimeWaiterCount());
            assertTrue(left.tryWrite(41));
            assertTrue(right.tryWrite(42));
            var first = plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR).orElseThrow();
            assertEquals("a", first.key());
            assertEquals(8L, first.version());
            assertEquals(41, first.selection().value());
            assertEquals("b", plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR).orElseThrow().key());
            assertEquals(0, left.pendingRegistrations());
            assertEquals(0, right.pendingRegistrations());
        }
        System.out.println("JAVA_THREE_GENERATION_RETIREMENT_PASS rounds=128");
    }
}
