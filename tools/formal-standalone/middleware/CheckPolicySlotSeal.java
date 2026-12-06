import dev.oreslang.runtime.SupervisorMiddlewarePolicySlot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class CheckPolicySlotSeal {
    private static long sequences, steps;
    private static void require(boolean ok) { if (!ok) throw new AssertionError("seal invariant"); }
    private static void replay(int[] ops, int capacity, int maxPins) {
        var slot = new SupervisorMiddlewarePolicySlot<>(1L, 1L, capacity, maxPins);
        long generation = 1;
        boolean sealed = false;
        long[] live = new long[2];
        var leases = new ArrayList<SupervisorMiddlewarePolicySlot<Long>.Lease>();
        leases.add(null); leases.add(null);
        for (int op : ops) {
            if (op < 2 && live[op] == 0) {
                boolean expected = !sealed && ((live[0] == 0 ? 0 : 1) + (live[1] == 0 ? 0 : 1)) < maxPins;
                boolean accepted = false;
                try { leases.set(op, slot.acquire()); accepted = true; }
                catch (IllegalStateException expectedRejection) { /* rejected */ }
                require(accepted == expected);
                if (accepted) live[op] = generation;
            } else if (op >= 2 && op < 4 && leases.get(op - 2) != null) {
                int i = op - 2;
                boolean accepted = false;
                try { leases.get(i).releaseAfterCleanup(); accepted = true; }
                catch (IllegalStateException expectedRejection) { /* rejected */ }
                require(accepted == (live[i] != 0));
                live[i] = 0;
            } else if (op == 4 || op == 5) {
                var projected = new HashSet<Long>();
                for (long g : live) if (g != 0) projected.add(g);
                projected.add(generation + 1);
                boolean expected = !sealed && op == 4 && projected.size() <= capacity;
                require(slot.publish(op == 4 ? generation : generation - 1, generation + 1) == expected);
                if (expected) generation++;
            } else if (op == 6) { slot.seal(); sealed = true; }
            var expectedRetained = new HashSet<Long>();
            if (!sealed) expectedRetained.add(generation);
            int pins = 0;
            for (int i = 0; i < 2; i++) if (live[i] != 0) {
                pins++; expectedRetained.add(live[i]);
                require(leases.get(i).generation() == live[i] && leases.get(i).policy() == live[i]);
            }
            require(slot.isSealed() == sealed && slot.isDrained() == (sealed && pins == 0));
            require(slot.generation() == generation && slot.activePins() == pins);
            require(slot.retainedGenerations() == expectedRetained.size());
            for (long g = 1; g <= generation; g++) require(slot.retains(g) == expectedRetained.contains(g));
            steps++;
        }
        sequences++;
    }
    private static void enumerate(int[] ops, int at, int g, int p) {
        if (at == ops.length) { replay(ops, g, p); return; }
        for (int i = 0; i < 7; i++) { ops[at] = i; enumerate(ops, at + 1, g, p); }
    }
    private static void await(CountDownLatch go) {
        try { require(go.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    public static void main(String[] args) throws Exception {
        for (int g = 1; g <= 3; g++) for (int p = 1; p <= 2; p++) enumerate(new int[5], 0, g, p);
        require(sequences == 100842 && steps == 504210);
        int trials = 0;
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < 512; i++) {
                var slot = new SupervisorMiddlewarePolicySlot<>(1L, 1L, 2, 2);
                var go = new CountDownLatch(1);
                var acquire = pool.submit(() -> {
                    await(go);
                    try { return slot.acquire(); }
                    catch (IllegalStateException expected) { return null; }
                });
                var publish = pool.submit(() -> { await(go); return slot.publish(1, 2L); });
                var seal = pool.submit(() -> { await(go); slot.seal(); });
                go.countDown();
                var lease = acquire.get(5, TimeUnit.SECONDS);
                boolean published = publish.get(5, TimeUnit.SECONDS);
                seal.get(5, TimeUnit.SECONDS);
                require(slot.isSealed() && slot.generation() == (published ? 2 : 1));
                require(!slot.publish(slot.generation(), 3L));
                try { slot.acquire(); throw new AssertionError("sealed acquisition"); }
                catch (IllegalStateException expected) { /* rejected */ }
                if (lease != null) {
                    require(!slot.isDrained() && slot.retainedGenerations() == 1);
                    require(lease.policy() == lease.generation() && slot.retains(lease.generation()));
                    require(published || lease.generation() == 1);
                    lease.releaseAfterCleanup();
                }
                slot.seal();
                require(slot.isDrained() && slot.activePins() == 0 && slot.retainedGenerations() == 0);
                trials++;
            }
        }
        System.out.printf("PASS: %d sequences; %d checked prefixes; %d concurrent trials%n", sequences, steps, trials);
    }
}
