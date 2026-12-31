package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** Bounded host-runtime refinement against independent FIFO and FAIR state.
 * Mirrors the JS reusable read-plan oracle; not guest compiler evidence. */
@Timeout(60)
final class SelectPlanQueueTraceOracleTest {
    @Test
    void exhaustiveImmediateAndFutureTracesPreserveFifoAndFairCredit() throws Exception {
        int edges = 0;
        for (int trace = 0; trace < 7776; trace++) {
            var left = new ChannelRuntime.Channel<Integer>(2);
            var right = new ChannelRuntime.Channel<Integer>(2);
            var channels = List.of(left, right);
            var queues = List.of(new ArrayDeque<Integer>(), new ArrayDeque<Integer>());
            var plan = ChannelRuntime.SelectPlan.from(List.of(
                    ChannelRuntime.read(left), ChannelRuntime.read(right)));
            int cursor = 0, serial = 0, bits = trace;
            for (int step = 0; step < 5; step++) {
                int action = bits % 6;
                bits /= 6;
                if (action < 2) {
                    int payload = serial++;
                    var queue = queues.get(action);
                    boolean writable = queue.size() < 2;
                    assertEquals(writable, channels.get(action).tryWrite(payload));
                    if (writable) queue.addLast(payload);
                } else if (action < 4) {
                    int i = action - 2;
                    assertEquals(Optional.ofNullable(queues.get(i).pollFirst()),
                            channels.get(i).tryRead());
                } else {
                    int winner = !queues.get(cursor).isEmpty() ? cursor :
                            !queues.get(1 - cursor).isEmpty() ? 1 - cursor : -1;
                    Integer payload = winner < 0 ? null : queues.get(winner).removeFirst();
                    if (action == 4) {
                        var observed = plan.trySelect(ChannelRuntime.SelectPolicy.FAIR);
                        assertEquals(winner >= 0, observed.isPresent());
                        if (winner >= 0) {
                            assertEquals(winner, observed.orElseThrow().index());
                            assertEquals(payload, observed.orElseThrow().value());
                        }
                    } else {
                        var future = plan.selectAsync(ChannelRuntime.SelectPolicy.FAIR);
                        if (winner < 0) {
                            assertFalse(future.isDone());
                            assertTrue(future.cancel(false));
                            assertThrows(CancellationException.class, future::join);
                        } else {
                            var observed = future.get(5, TimeUnit.SECONDS);
                            assertEquals(winner, observed.index());
                            assertEquals(payload, observed.value());
                            assertFalse(future.cancel(false));
                        }
                    }
                    if (winner >= 0) cursor = 1 - winner;
                }
                assertEquals(0, left.pendingRegistrations());
                assertEquals(0, right.pendingRegistrations());
                edges++;
            }
            // Exact unconsumed suffix, not only the selected values.
            for (int i = 0; i < 2; i++) {
                for (int item : queues.get(i))
                    assertEquals(item, channels.get(i).tryRead().orElseThrow());
                assertTrue(channels.get(i).tryRead().isEmpty());
            }
        }
        assertEquals(38880, edges);
        System.out.println("JAVA_READ_PLAN_HOST_ORACLE_PASS traces=7776 transitions=" + edges);
    }

    @Test
    void exhaustiveThreeChannelTracesPreserveFifoAndFairCredit() throws Exception {
        int edges = 0;
        for (int trace = 0; trace < 32768; trace++) {
            var left = new ChannelRuntime.Channel<Integer>(2);
            var right = new ChannelRuntime.Channel<Integer>(2);
            var third = new ChannelRuntime.Channel<Integer>(2);
            var channels = List.of(left, right, third);
            var queues = List.of(new ArrayDeque<Integer>(), new ArrayDeque<Integer>(), new ArrayDeque<Integer>());
            var plan = ChannelRuntime.SelectPlan.from(List.of(
                    ChannelRuntime.read(left), ChannelRuntime.read(right), ChannelRuntime.read(third)));
            int cursor = 0, serial = 0, bits = trace;
            for (int step = 0; step < 5; step++) {
                int action = bits % 8;
                bits /= 8;
                if (action < 3) {
                    int payload = serial++;
                    var queue = queues.get(action);
                    boolean writable = queue.size() < 2;
                    assertEquals(writable, channels.get(action).tryWrite(payload));
                    if (writable) queue.addLast(payload);
                } else if (action < 6) {
                    int i = action - 3;
                    assertEquals(Optional.ofNullable(queues.get(i).pollFirst()),
                            channels.get(i).tryRead());
                } else {
                    int winner = -1;
                    for (int offset = 0; offset < 3; offset++) {
                        int i = (cursor + offset) % 3;
                        if (!queues.get(i).isEmpty()) { winner = i; break; }
                    }
                    Integer payload = winner < 0 ? null : queues.get(winner).removeFirst();
                    if (action == 6) {
                        var observed = plan.trySelect(ChannelRuntime.SelectPolicy.FAIR);
                        assertEquals(winner >= 0, observed.isPresent());
                        if (winner >= 0) {
                            assertEquals(winner, observed.orElseThrow().index());
                            assertEquals(payload, observed.orElseThrow().value());
                        }
                    } else {
                        var future = plan.selectAsync(ChannelRuntime.SelectPolicy.FAIR);
                        if (winner < 0) {
                            assertFalse(future.isDone());
                            assertTrue(future.cancel(false));
                            assertThrows(CancellationException.class, future::join);
                        } else {
                            var observed = future.get(5, TimeUnit.SECONDS);
                            assertEquals(winner, observed.index());
                            assertEquals(payload, observed.value());
                            assertFalse(future.cancel(false));
                        }
                    }
                    if (winner >= 0) cursor = (winner + 1) % 3;
                }
                assertEquals(0, left.pendingRegistrations());
                assertEquals(0, right.pendingRegistrations());
                assertEquals(0, third.pendingRegistrations());
                edges++;
            }
            // Exact unconsumed suffix, not only the selected values.
            for (int i = 0; i < 3; i++) {
                for (int item : queues.get(i))
                    assertEquals(item, channels.get(i).tryRead().orElseThrow());
                assertTrue(channels.get(i).tryRead().isEmpty());
            }
        }
        assertEquals(163840, edges);
        System.out.println("JAVA_READ_PLAN_THREE_CASE_HOST_ORACLE_PASS traces=32768 transitions=" + edges);
    }

    @Test
    void threeArmFairReuseWithMissAndCancellationPreservesExactPayloads() throws Exception {
        var channels = List.of(new ChannelRuntime.Channel<Integer>(1),
                new ChannelRuntime.Channel<Integer>(1), new ChannelRuntime.Channel<Integer>(1));
        var plan = ChannelRuntime.SelectPlan.from(List.of(ChannelRuntime.read(channels.get(0)),
                ChannelRuntime.read(channels.get(1)), ChannelRuntime.read(channels.get(2))));
        for (int round = 0; round < 3334; round++) {
            assertTrue(plan.trySelect(ChannelRuntime.SelectPolicy.FAIR).isEmpty());
            var miss = plan.selectAsync(ChannelRuntime.SelectPolicy.FAIR);
            assertTrue(miss.cancel(false));
            assertThrows(CancellationException.class, miss::join);
            for (int i = 0; i < 3; i++) {
                assertEquals(0, channels.get(i).pendingRegistrations());
                assertTrue(channels.get(i).tryWrite(round * 3 + i));
            }
            for (int i = 0; i < 3; i++) {
                var got = i % 2 == 0
                        ? plan.trySelect(ChannelRuntime.SelectPolicy.FAIR).orElseThrow()
                        : plan.selectAsync(ChannelRuntime.SelectPolicy.FAIR).get(5, TimeUnit.SECONDS);
                assertEquals(i, got.index());
                assertEquals(round * 3 + i, got.value());
                for (var channel : channels) assertEquals(0, channel.pendingRegistrations());
            }
            for (var channel : channels) assertTrue(channel.tryRead().isEmpty());
        }
        System.out.println("JAVA_THREE_ARM_FAIR_PASS selections=10002");
    }
}
