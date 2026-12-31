package dev.oreslang.runtime;

import java.util.function.LongUnaryOperator;

/** Single synchronous host scope. Its children own one scalar DATA slot each. */
final class StaticWorkers implements AutoCloseable {
    private final Child[] children;
    private final long[] terminal;
    private final ActorSpawnReservation quota;
    private int count;
    private boolean closed;

    // Hosted policy for the entire closed group, before the first READY event.
    static boolean admit(int children) {
        String limit = System.getenv("ATTO_WORKERS_MAX_CHILDREN");
        if (limit == null) return true;
        if (limit.length() != 1 || limit.charAt(0) < '1' || limit.charAt(0) > '8') {
            System.err.println("E_SPAWN_POLICY");
            return false;
        }
        if (children > limit.charAt(0) - '0') {
            System.err.println("E_SPAWN_QUOTA");
            return false;
        }
        return true;
    }

    StaticWorkers(int capacity) {
        if (capacity < 1 || capacity > 8) throw new IllegalArgumentException("E_CAPACITY");
        children = new Child[capacity];
        terminal = new long[capacity];
        quota = new ActorSpawnReservation(new ActorSpawnReservation.Charge(
                8L * capacity, capacity, 8L * capacity, capacity));
    }

    Child spawn(boolean serial) {
        return spawn(serial, 0, false);
    }

    Child counter(long initial) {
        return spawn(true, initial, true);
    }

    private Child spawn(boolean serial, long initial, boolean persistent) {
        if (closed || count == children.length) throw new IllegalStateException("E_CLOSED");
        var permit = quota.reserve(new ActorSpawnReservation.Charge(8, 1, 8, 1), 1);
        boolean installed = false;
        try {
            var lease = quota.beginInit(permit);
            Child child;
            try {
                child = new Child(count, permit, serial, persistent, initial);
            } catch (RuntimeException | Error e) {
                quota.completeInit(lease, false);
                throw e;
            }
            if (!quota.completeInit(lease, true)) throw new IllegalStateException("E_INIT");
            children[count++] = child;
            installed = true;
            System.err.println(serial ? "ready Serial" : "ready Concurrent");
            return child;
        } finally {
            if (!installed) {
                quota.retire(permit);
                quota.releaseAfterQuiescence(permit);
            }
        }
    }

    final class Child {
        private final int index;
        private final ActorSpawnReservation.Permit permit;
        private final ActorReceiveAdmission gate;
        private boolean retired;
        private long slot;
        private long state;
        private final boolean persistent;

        private Child(int index, ActorSpawnReservation.Permit permit, boolean serial, boolean persistent, long initial) {
            this.persistent = persistent;
            this.state = initial;
            this.index = index;
            this.permit = permit;
            gate = serial ? ActorReceiveAdmission.serial(permit.generation)
                          : ActorReceiveAdmission.concurrent(permit.generation, 1);
        }

        long add(long value) {
            if (!persistent) throw new IllegalStateException("E_MODE");
            return dispatch(value, mail -> state = Math.addExact(state, mail));
        }

        void stop() {
            if (!persistent || retired) throw new IllegalStateException("E_STALE");
            retire();
        }

        long send(long value, LongUnaryOperator receive) {
            if (persistent) throw new IllegalStateException("E_MODE");
            return dispatch(value, receive);
        }

        private long dispatch(long value, LongUnaryOperator receive) {
            if (retired || closed || !quota.mayReceive(permit)) throw new IllegalStateException("E_STALE");
            try (var credit = quota.tryEnterReceiveChecked(permit);
                 var turn = gate.tryEnter(permit.generation)) {
                if (credit == null || turn == null) throw new IllegalStateException("E_FULL");
                slot = value;
                System.err.println("sent");
                return receive.applyAsLong(slot);
            } finally {
                slot = 0;
                if (!persistent) retire();
            }
        }

        private void retire() {
            if (retired) return;
            quota.retire(permit);
            gate.fence();
            gate.close();
            if (gate.activeReceives() != 0) throw new IllegalStateException("E_LIVE");
            state = slot = 0;
            quota.releaseAfterQuiescence(permit);
            retired = true;
            terminal[index] = permit.generation;
        }

        void done() {
            if (!retired || terminal[index] != permit.generation) throw new IllegalStateException("E_STALE");
            terminal[index] = 0;
            System.err.println("done");
        }
    }

    void write(long value) {
        System.out.print(value);
        if (System.out.checkError()) throw new IllegalStateException("E_OUTPUT");
        System.err.println("output");
    }

    @Override public void close() {
        closed = true;
        for (int i = 0; i < count; i++) children[i].retire();
        if (!quota.usage().equals(new ActorSpawnReservation.Usage(0, 0, 0, 0)))
            throw new IllegalStateException("E_LEAK");
    }
}
