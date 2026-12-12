package dev.oreslang.runtime;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class StaticSelectCommitFairnessRecoveryTest {
    @Test
    void freshDescriptorsRotateOnlyOnCommittedNonDefaultWinner() {
        var a = new ChannelRuntime.Channel<Integer>(2);
        var b = new ChannelRuntime.Channel<Integer>(2);
        var cursor = new ChannelRuntime.StaticSiteCursor();
        var cases = List.of(ChannelRuntime.read(a), ChannelRuntime.read(b));
        assertTrue(ChannelRuntime.SelectSet.forStaticSite(cases, cursor).trySelect().isEmpty());
        assertEquals(0L, cursor.positionForTesting());
        var fallback = ChannelRuntime.SelectSet.forStaticSite(
            List.of(ChannelRuntime.read(a), ChannelRuntime.read(b), ChannelRuntime.defaultCase()), cursor);
        assertEquals(2, fallback.trySelect().orElseThrow().index());
        assertEquals(0L, cursor.positionForTesting());
        assertTrue(a.tryWrite(1));
        assertTrue(b.tryWrite(2));
        assertEquals(0, ChannelRuntime.SelectSet.forStaticSite(cases, cursor).trySelect().orElseThrow().index());
        assertEquals(1L, cursor.positionForTesting());
        assertTrue(a.tryWrite(3));
        assertEquals(1, ChannelRuntime.SelectSet.forStaticSite(cases, cursor).trySelect().orElseThrow().index());
        assertEquals(0L, cursor.positionForTesting());
    }

    @Test
    void cancellationAndPriorityCannotSpendFairCredit() {
        var a = new ChannelRuntime.Channel<Integer>(2);
        var b = new ChannelRuntime.Channel<Integer>(2);
        var cursor = new ChannelRuntime.StaticSiteCursor(1);
        var cases = List.of(ChannelRuntime.read(a), ChannelRuntime.read(b));
        var pending = ChannelRuntime.SelectSet.forStaticSite(cases, cursor).selectAsync();
        assertTrue(pending.cancel(false));
        assertEquals(1L, cursor.positionForTesting());
        assertEquals(0, a.pendingRegistrations());
        assertEquals(0, b.pendingRegistrations());
        assertTrue(a.tryWrite(1));
        assertTrue(b.tryWrite(2));
        assertEquals(0, ChannelRuntime.SelectSet.forStaticSite(cases, cursor)
            .trySelect(ChannelRuntime.SelectPolicy.PRIORITY).orElseThrow().index());
        assertEquals(1L, cursor.positionForTesting());
        assertTrue(a.tryWrite(3));
        assertEquals(1, ChannelRuntime.SelectSet.forStaticSite(cases, cursor).trySelect().orElseThrow().index());
        assertEquals(0L, cursor.positionForTesting());
    }

    @Test
    void oldDynamicGenerationCompletionDoesNotRotateNewGeneration() {
        var oldA = new ChannelRuntime.Channel<Integer>(2);
        var oldB = new ChannelRuntime.Channel<Integer>(2);
        var newA = new ChannelRuntime.Channel<Integer>(2);
        var newB = new ChannelRuntime.Channel<Integer>(2);
        var plan = new ChannelRuntime.DynamicSelectPlan<String>();
        plan.put("a", ChannelRuntime.read(oldA));
        plan.put("b", ChannelRuntime.read(oldB));
        long originalVersion = plan.version();
        var pending = plan.selectKeyedAsync(ChannelRuntime.SelectPolicy.FAIR);
        plan.put("a", ChannelRuntime.read(newA));
        plan.put("b", ChannelRuntime.read(newB));
        assertTrue(oldA.tryWrite(42));
        var oldResult = pending.join();
        assertEquals(originalVersion, oldResult.version());
        assertEquals("a", oldResult.key());
        assertEquals(42, oldResult.selection().value());
        assertEquals(0, oldA.pendingRegistrations());
        assertEquals(0, oldB.pendingRegistrations());
        assertTrue(newA.tryWrite(10));
        assertTrue(newB.tryWrite(20));
        var fresh = plan.trySelectKeyed(ChannelRuntime.SelectPolicy.FAIR).orElseThrow();
        assertEquals(plan.version(), fresh.version());
        assertEquals("a", fresh.key());
        assertEquals(10, fresh.selection().value());
    }

    @Test
    void independentSitesNeverShareCreditAndCancelledFutureDetaches() {
        var a = new ChannelRuntime.Channel<Integer>(2);
        var producer = new OresFuture<Integer>();
        var first = new ChannelRuntime.StaticSiteCursor();
        var second = new ChannelRuntime.StaticSiteCursor();
        var cases = List.of(ChannelRuntime.read(a), ChannelRuntime.await(producer));
        var cancelled = ChannelRuntime.SelectSet.forStaticSite(cases, first).selectAsync();
        assertEquals(1, producer.pendingRuntimeWaiterCount());
        assertTrue(cancelled.cancel(false));
        assertEquals(0, producer.pendingRuntimeWaiterCount());
        assertFalse(producer.isDone());
        assertTrue(a.tryWrite(9));
        assertEquals(0, ChannelRuntime.SelectSet.forStaticSite(cases, first)
                .trySelect().orElseThrow().index());
        assertEquals(1L, first.positionForTesting());
        assertEquals(0L, second.positionForTesting());
        assertEquals(0, a.pendingRegistrations());
    }
}
