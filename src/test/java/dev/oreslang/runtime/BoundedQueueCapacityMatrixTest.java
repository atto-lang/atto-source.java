package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Concrete capacity and pending-budget matrix with identity conservation. */
final class BoundedQueueCapacityMatrixTest {
    private static void admitted(BoundedQueueRuntime.PushResult<Object> result) {
        assertEquals(BoundedQueueRuntime.PushStatus.ADMITTED, result.status());
        assertNull(result.rejectedValue());
    }
    private static void rejected(BoundedQueueRuntime.PushResult<Object> result,
            BoundedQueueRuntime.PushStatus status, Object value) {
        assertEquals(status, result.status());
        assertSame(value, result.rejectedValue());
    }
    @Test @Timeout(30)
    void capacityBudgetAndCloseMatrix() throws Exception {
        int histories = 0;
        for (int capacity : new int[]{1, 2, 4, 8}) {
            for (int budget : new int[]{1, 2, 3, 4}) {
                for (int cancelled = 0; cancelled < budget; cancelled++) {
                    var q = new BoundedQueueRuntime<Object>(capacity, budget);
                    var seeds = new ArrayList<Object>();
                    var values = new ArrayList<Object>();
                    var tickets = new ArrayList<BoundedQueueRuntime.Ticket>();
                    var receipts = new ArrayList<OresFuture<BoundedQueueRuntime.PushResult<Object>>>();
                    for (int i = 0; i < capacity; i++) {
                        var v = new Object(); seeds.add(v); admitted(q.tryPush(v, q.newTicket()));
                    }
                    for (int i = 0; i < budget; i++) {
                        var v = new Object(); var t = q.newTicket();
                        values.add(v); tickets.add(t); receipts.add(q.pushAsync(v, t));
                        assertFalse(receipts.get(i).isDone());
                    }
                    Object excess = new Object();
                    var extra = q.newTicket();
                    rejected(q.pushAsync(excess, extra).get(5, TimeUnit.SECONDS),
                            BoundedQueueRuntime.PushStatus.RESOURCE_LIMIT, excess);
                    assertEquals(budget, q.pendingRegistrations());
                    assertTrue(tickets.get(cancelled).cancel());
                    rejected(receipts.get(cancelled).get(5, TimeUnit.SECONDS),
                            BoundedQueueRuntime.PushStatus.CANCELLED, values.get(cancelled));
                    assertFalse(tickets.get(cancelled).cancel());
                    assertEquals(budget - 1, q.pendingRegistrations());
                    assertSame(seeds.get(0), q.tryPop().value());
                    int first = budget == 1 ? -1 : cancelled == 0 ? 1 : 0;
                    if (first >= 0) {
                        admitted(receipts.get(first).get(5, TimeUnit.SECONDS));
                        assertFalse(tickets.get(first).cancel());
                    }
                    assertTrue(q.closeQueue());
                    for (int i = 0; i < budget; i++) {
                        if (i != cancelled && i != first)
                            rejected(receipts.get(i).get(5, TimeUnit.SECONDS),
                                    BoundedQueueRuntime.PushStatus.CLOSED, values.get(i));
                        assertTrue(tickets.get(i).isSettled());
                    }
                    List<Object> expected = new ArrayList<>(seeds.subList(1, seeds.size()));
                    if (first >= 0) expected.add(values.get(first));
                    for (Object v : expected) assertSame(v, q.tryPop().value());
                    assertEquals(BoundedQueueRuntime.PopStatus.CLOSED_DRAINED, q.tryPop().status());
                    assertEquals(0, q.pendingRegistrations());
                    assertEquals(0, q.size());
                    assertFalse(q.closeQueue());
                    histories++;
                }
            }
        }
        assertEquals(40, histories);
        System.out.println("QUEUE_CAPACITY_MATRIX_PASS histories=" + histories + " capacities=4 budgets=4");
    }
}
