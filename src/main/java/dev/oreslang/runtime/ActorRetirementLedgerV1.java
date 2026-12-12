package dev.oreslang.runtime;

import java.util.IdentityHashMap;

/** Trusted host obligation ledger. Not a scheduler or an OS I/O fence. */
final class ActorRetirementLedgerV1 {
    static final class Ticket { private Ticket() {} }
    private enum Stage { HANDLER, IO, CALLBACK }
    record Stats(int handlers, int io, int callbacks, boolean closing, boolean retired) {}
    private final int limit;
    private final IdentityHashMap<Ticket, Stage> live = new IdentityHashMap<>();
    private boolean closing, retired;

    ActorRetirementLedgerV1(int limit) {
        if (limit < 1 || limit > 4096) throw new IllegalArgumentException("bounds");
        this.limit = limit;
    }
    private Ticket add(Stage stage) {
        if (retired) throw new IllegalStateException("retired");
        if (live.size() == limit) throw new IllegalStateException("full");
        var token = new Ticket(); live.put(token, stage); return token;
    }
    private void require(Ticket token, Stage stage) {
        if (live.get(token) != stage) throw new IllegalStateException("obligation");
    }
    // Scheduler integration must hold its dispatch/retirement exclusion too.
    synchronized Ticket begin_handler() {
        if (closing) throw new IllegalStateException("closing");
        return add(Stage.HANDLER);
    }
    synchronized Ticket launch_io(Ticket handler) { require(handler, Stage.HANDLER); return add(Stage.IO); }
    synchronized void complete_io(Ticket t) { require(t, Stage.IO); live.put(t, Stage.CALLBACK); }
    synchronized void start_callback(Ticket t) { require(t, Stage.CALLBACK); live.put(t, Stage.HANDLER); }
    synchronized void finish_handler(Ticket t) { require(t, Stage.HANDLER); live.remove(t); }
    synchronized void close() { closing = true; }
    synchronized boolean try_retire() {
        if (!closing || !live.isEmpty()) return false;
        retired = true; return true;
    }
    synchronized Stats stats() {
        int h = 0, i = 0, c = 0;
        for (var stage : live.values()) switch (stage) {
            case HANDLER -> h++;
            case IO -> i++;
            case CALLBACK -> c++;
        }
        return new Stats(h, i, c, closing, retired);
    }
}
