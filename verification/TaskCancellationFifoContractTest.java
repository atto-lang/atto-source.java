package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual host-runtime characterization of one dispatch lane, not global FIFO. */
public final class TaskCancellationFifoContractTest {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void order(boolean reverse, int suppress) throws Exception {
        var source = new TaskCancellation();
        var targets = new TaskCancellation[]{new TaskCancellation(), new TaskCancellation(), new TaskCancellation()};
        var observed = new ArrayList<Integer>();
        var links = new TaskCancellation.Subscription[3];
        for (int i = 0; i < targets.length; i++) {
            final int index = i;
            targets[i].onCancel(() -> observed.add(index));
        }
        for (int i = 0; i < targets.length; i++) {
            int index = reverse ? targets.length - 1 - i : i;
            links[index] = targets[index].linkCancellationFrom(source);
        }
        TaskCancellationDispatch.dispatch(() -> {
            require(source.cancel("origin"), "source cancellation failed");
            require(observed.isEmpty(), "callback escaped deferred drain");
            if (suppress == 1) links[1].close();
            if (suppress == 2) targets[1].retire();
        });
        var expected = new ArrayList<Integer>();
        for (int i = 0; i < targets.length; i++) {
            int index = reverse ? targets.length - 1 - i : i;
            if (index != 1 || suppress == 0) expected.add(index);
        }
        require(observed.equals(expected), "FIFO mismatch: " + observed + " expected " + expected);
        for (int i = 0; i < targets.length; i++) {
            require(targets[i].isCancelled() == (i != 1 || suppress == 0), "target state mismatch");
            if (targets[i].isCancelled()) require("linked:origin".equals(targets[i].cancellationReason()), "first reason changed");
            TaskCancellationLinkReceiptTest.empty(source, targets[i]);
        }
    }

    private static void cycle(boolean reverseStart) throws Exception {
        var a = new TaskCancellation();
        var b = new TaskCancellation();
        var c = new TaskCancellation();
        var observed = new ArrayList<Integer>();
        a.onCancel(() -> observed.add(0));
        b.onCancel(() -> observed.add(1));
        c.onCancel(() -> observed.add(2));
        b.linkCancellationFrom(a);
        c.linkCancellationFrom(a);
        a.linkCancellationFrom(b);
        var root = reverseStart ? b : a;
        require(root.cancel("root"), "initial cycle cancellation failed");
        require(observed.equals(reverseStart ? List.of(1, 0, 2) : List.of(0, 1, 2)), "cycle order/duplicate: " + observed);
        require(a.isCancelled() && b.isCancelled() && c.isCancelled(), "cycle did not settle");
        require("root".equals(root.cancellationReason()), "cycle changed original reason");
        require("linked:root".equals((reverseStart ? a : b).cancellationReason()), "linked reason mismatch");
        require(!a.cancel("again") && !b.cancel("again") && !c.cancel("again"), "second cancellation accepted");
        TaskCancellationLinkReceiptTest.empty(a, b);
        TaskCancellationLinkReceiptTest.empty(a, c);
        TaskCancellationLinkReceiptTest.empty(b, a);
    }

    private static void chain(int count) throws Exception {
        var nodes = new TaskCancellation[count];
        var seen = new AtomicInteger();
        var firstMismatch = new AtomicInteger(-1);
        for (int i = 0; i < count; i++) {
            nodes[i] = new TaskCancellation();
            final int expected = i;
            nodes[i].onCancel(() -> {
                if (seen.getAndIncrement() != expected) firstMismatch.compareAndSet(-1, expected);
            });
            if (i != 0) nodes[i].linkCancellationFrom(nodes[i - 1]);
        }
        require(nodes[0].cancel("origin"), "chain root cancellation failed");
        require(seen.get() == count, "chain notification count");
        require(firstMismatch.get() == -1, "chain order mismatch at " + firstMismatch.get());
        for (int i = 0; i < count; i++) {
            require(nodes[i].isCancelled(), "chain lost cancellation at " + i);
            require((i == 0 ? "origin" : "linked:origin").equals(nodes[i].cancellationReason()), "chain reason changed");
            if (i != 0) TaskCancellationLinkReceiptTest.empty(nodes[i - 1], nodes[i]);
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean reverse : new boolean[]{false, true}) {
            for (int suppress = 0; suppress < 3; suppress++) order(reverse, suppress);
            cycle(reverse);
        }
        chain(4096);
        System.out.println("JAVA_CANCELLATION_FIFO_PASS order_cases=6 cycle_cases=2 chain_nodes=4096 stack_kib=256");
    }
}
