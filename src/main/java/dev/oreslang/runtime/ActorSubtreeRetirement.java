package dev.oreslang.runtime;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Runtime-only aggregation of local retirement barriers, not a STOP executor. */
final class ActorSubtreeRetirement {
    private final CountDownLatch settled = new CountDownLatch(1);
    private ActorSubtreeRetirement parent;
    private boolean attached;
    private int pendingChildren;
    private boolean localComplete;
    private boolean allQualified = true;

    /** Called once, before publishing the new child, under the parent lifecycle gate. */
    synchronized void attachTo(ActorSubtreeRetirement owner) {
        Objects.requireNonNull(owner);
        if (owner == this || attached || localComplete || pendingChildren != 0)
            throw new IllegalStateException("invalid subtree attachment");
        synchronized (owner) {
            if (owner.localComplete) throw new IllegalStateException("retired parent");
            owner.pendingChildren = Math.incrementExact(owner.pendingChildren);
        }
        parent = owner;
        attached = true;
    }

    /** Called after the local retirement latch opens, never before. */
    void completeLocal(boolean qualified) {
        ActorSubtreeRetirement node = this;
        boolean local = true;
        // Iterative upward propagation; never hold two node monitors here.
        while (node != null) {
            ActorSubtreeRetirement next;
            synchronized (node) {
                if (local) {
                    if (node.localComplete) throw new IllegalStateException("duplicate retirement");
                    node.localComplete = true;
                } else {
                    if (node.pendingChildren == 0) throw new IllegalStateException("unmatched child retirement");
                    node.pendingChildren--;
                }
                node.allQualified &= qualified;
                if (!node.localComplete || node.pendingChildren != 0) return;
                qualified = node.allQualified;
                next = node.parent;
                node.parent = null;
                node.settled.countDown();
            }
            node = next;
            local = false;
        }
    }

    synchronized boolean qualified() {
        return settled.getCount() == 0 && allQualified;
    }

    boolean awaitQualified(long timeout, TimeUnit unit) throws InterruptedException {
        return settled.await(timeout, unit) && qualified();
    }
}
