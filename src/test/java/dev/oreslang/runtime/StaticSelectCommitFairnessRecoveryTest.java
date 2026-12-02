package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class StaticSelectCommitFairnessRecoveryTest {
    @Test
    void freshDescriptorsRotateOnlyOnCommittedNonDefaultWinner() {
        var a = new ChannelRuntime.Channel<Integer>(2);
        var b = new ChannelRuntime.Channel<Integer>(2);
        var cursor = new AtomicLong();
        var cases = List.of(ChannelRuntime.read(a), ChannelRuntime.read(b));
        assertTrue(ChannelRuntime.SelectSet.forStaticSite(cases, cursor).trySelect().isEmpty());
        assertEquals(0L, cursor.get());
        var fallback = ChannelRuntime.SelectSet.forStaticSite(
            List.of(ChannelRuntime.read(a), ChannelRuntime.read(b), ChannelRuntime.defaultCase()), cursor);
        assertEquals(2, fallback.trySelect().orElseThrow().index());
        assertEquals(0L, cursor.get());
        assertTrue(a.tryWrite(1));
        assertTrue(b.tryWrite(2));
        assertEquals(0, ChannelRuntime.SelectSet.forStaticSite(cases, cursor).trySelect().orElseThrow().index());
        assertEquals(1L, cursor.get());
        assertTrue(a.tryWrite(3));
        assertEquals(1, ChannelRuntime.SelectSet.forStaticSite(cases, cursor).trySelect().orElseThrow().index());
        assertEquals(0L, cursor.get());
    }

    @Test
    void cancellationAndPriorityCannotSpendFairCredit() {
        var a = new ChannelRuntime.Channel<Integer>(2);
        var b = new ChannelRuntime.Channel<Integer>(2);
        var cursor = new AtomicLong(1);
        var cases = List.of(ChannelRuntime.read(a), ChannelRuntime.read(b));
        var pending = ChannelRuntime.SelectSet.forStaticSite(cases, cursor).selectAsync();
        assertTrue(pending.cancel(false));
        assertEquals(1L, cursor.get());
        assertEquals(0, a.pendingRegistrations());
        assertEquals(0, b.pendingRegistrations());
        assertTrue(a.tryWrite(1));
        assertTrue(b.tryWrite(2));
        assertEquals(0, ChannelRuntime.SelectSet.forStaticSite(cases, cursor)
            .trySelect(ChannelRuntime.SelectPolicy.PRIORITY).orElseThrow().index());
        assertEquals(1L, cursor.get());
        assertTrue(a.tryWrite(3));
        assertEquals(1, ChannelRuntime.SelectSet.forStaticSite(cases, cursor).trySelect().orElseThrow().index());
        assertEquals(0L, cursor.get());
    }
}
