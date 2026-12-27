package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/** Abstract three-child lifetime contract, not a JVM runtime refinement proof. */
public final class ChildLifetimeBarrierModel {
    private static final int N = 3;
    private static final int CANCELLED = 1, SEALED = 2, READY = 4, DELIVERED = 8;
    // Per-child state: 0 unused, 1 live, 2 cancelled but live, 3 retired.
    private record State(int children, int flags) {
        int child(int i) { return (children >>> (2 * i)) & 3; }
        boolean has(int flag) { return (flags & flag) != 0; }
        State child(int i, int v) {
            return new State((children & ~(3 << (2 * i))) | (v << (2 * i)), flags);
        }
        State flag(int flag) { return new State(children, flags | flag); }
        int debt(boolean omitCancelled) {
            int count = 0;
            for (int i = 0; i < N; i++) {
                if (child(i) == 1 || (!omitCancelled && child(i) == 2)) count++;
            }
            return count;
        }
        State publish(boolean mutant) {
            return has(SEALED) && debt(mutant) == 0 ? flag(READY) : this;
        }
    }
    private static void check(boolean value) {
        if (!value) throw new AssertionError("child lifetime invariant");
    }
    private static void add(ArrayDeque<State> queue, Set<State> seen, State state) {
        State next = state.publish(false);
        if (seen.add(next)) queue.add(next);
    }
    public static void main(String[] args) {
        var queue = new ArrayDeque<State>();
        var seen = new HashSet<State>();
        add(queue, seen, new State(0, 0));
        int edges = 0, earlyReady = 0, lateAdmission = 0, terminal = 0;
        while (!queue.isEmpty()) {
            State s = queue.remove();
            check(s.has(READY) == (s.has(SEALED) && s.debt(false) == 0));
            check(!s.has(DELIVERED) || s.has(READY));
            if (s.has(DELIVERED)) terminal++;
            if (!s.has(SEALED)) {
                add(queue, seen, s.flag(SEALED)); edges++;
            }
            if (!s.has(CANCELLED)) {
                State t = s.flag(CANCELLED);
                for (int i = 0; i < N; i++) if (t.child(i) == 1) t = t.child(i, 2);
                check(t.debt(false) == s.debt(false));
                add(queue, seen, t); edges++;
            }
            for (int i = 0; i < N; i++) {
                int v = s.child(i);
                if (v == 0 && !s.has(SEALED)) {
                    add(queue, seen, s.child(i, s.has(CANCELLED) ? 2 : 1)); edges++;
                }
                if (v == 1 || v == 2) {
                    add(queue, seen, s.child(i, 3)); edges++;
                }
                if (v == 0 && s.has(SEALED) && s.has(READY)) {
                    State mutant = s.child(i, s.has(CANCELLED) ? 2 : 1);
                    check(mutant.has(READY) && mutant.debt(false) > 0);
                    lateAdmission++;
                }
            }
            if (s.has(READY) && !s.has(DELIVERED)) {
                add(queue, seen, s.flag(DELIVERED)); edges++;
            }
            if (!s.has(READY) && s.publish(true).has(READY)) {
                check(s.debt(false) > 0); earlyReady++;
            }
        }
        check(earlyReady > 0 && lateAdmission > 0 && terminal > 0);
        System.out.printf("CHILD_LIFETIME_MODEL_PASS states=%d edges=%d delivered=%d omitCancelled=%d lateAdmission=%d%n",
                seen.size(), edges, terminal, earlyReady, lateAdmission);
    }
}
