package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Host-only protocol transition ledger; transport authentication and actual
 * actor-state commit must be supplied by the trusted runtime integration. */
final class ProtocolSessionLedgerV1 {
    record Rule(String from, String request, String to, Class<?> reply) {
        Rule { Objects.requireNonNull(from); Objects.requireNonNull(request);
            Objects.requireNonNull(to); Objects.requireNonNull(reply); }
    }
    private record Key(String state, String request) { }
    private enum Phase { OWNED, PREPARED, ADMITTED, COMMITTED }
    enum Cancellation { REJECTED, NOT_ADMITTED, OUTCOME_UNKNOWN, COMMITTED }
    static final class Handle {
        private final long session, generation;
        private final String state;
        private Handle(long session, long generation, String state) {
            this.session = session; this.generation = generation; this.state = state;
        }
        String state() { return state; }
    }
    static final class Pending {
        private final long session, generation, ordinal;
        private final Rule rule;
        private Pending(long session, long generation, long ordinal, Rule rule) {
            this.session = session; this.generation = generation;
            this.ordinal = ordinal; this.rule = rule;
        }
    }
    private static final class Slot {
        Handle handle;
        Pending pending;
        Phase phase = Phase.OWNED;
        long ordinal;
        Slot(Handle handle) { this.handle = handle; }
    }
    private final Map<Key, Rule> rules = new HashMap<>();
    private final Map<Long, Slot> slots = new HashMap<>();
    private final String initial, terminal;
    private final int capacity;
    private final long limit;
    private long generation = 1, lastSession;
    private boolean retired;

    ProtocolSessionLedgerV1(String initial, String terminal, int capacity, long limit, Rule... graph) {
        this.initial = Objects.requireNonNull(initial);
        this.terminal = Objects.requireNonNull(terminal);
        if (initial.isEmpty() || terminal.isEmpty() || initial.equals(terminal) || capacity < 1 || capacity > 256 || limit < 1 || graph.length > 256)
            throw new IllegalArgumentException("invalid bounds");
        this.capacity = capacity; this.limit = limit;
        for (Rule r : graph) {
            if (r.from().isEmpty() || r.request().isEmpty() || r.to().isEmpty() ||
                    r.from().equals(terminal) || rules.putIfAbsent(new Key(r.from(), r.request()), r) != null)
                throw new IllegalArgumentException("invalid transition");
        }
    }
    synchronized Optional<Handle> open() {
        if (retired || slots.size() == capacity || lastSession == limit) return Optional.empty();
        var h = new Handle(++lastSession, generation, initial);
        slots.put(h.session, new Slot(h));
        return Optional.of(h);
    }
    synchronized Optional<Pending> prepare(Handle handle, String request) {
        Slot s = live(handle);
        if (s == null) return Optional.empty();
        Rule r = rules.get(new Key(handle.state, request));
        if (r == null) return Optional.empty();
        if (s.ordinal == limit) { slots.remove(handle.session); return Optional.empty(); }
        var p = new Pending(handle.session, generation, ++s.ordinal, r);
        s.handle = null; s.pending = p; s.phase = Phase.PREPARED;
        return Optional.of(p);
    }
    synchronized boolean admit(Pending p) { return advance(p, Phase.PREPARED, Phase.ADMITTED); }
    synchronized boolean commit(Pending p) { return advance(p, Phase.ADMITTED, Phase.COMMITTED); }
    synchronized Optional<Handle> reply(Pending p, Object response) {
        Slot s = live(p);
        if (s == null || s.phase != Phase.COMMITTED || response == null || response.getClass() != p.rule.reply())
            return Optional.empty();
        var h = new Handle(p.session, generation, p.rule.to());
        s.pending = null; s.handle = h; s.phase = Phase.OWNED;
        return Optional.of(h);
    }
    synchronized Cancellation cancelOutcome(Pending p) {
        Slot s = live(p);
        if (s == null) return Cancellation.REJECTED;
        var outcome = switch (s.phase) {
            case PREPARED -> Cancellation.NOT_ADMITTED;
            case ADMITTED -> Cancellation.OUTCOME_UNKNOWN;
            case COMMITTED -> Cancellation.COMMITTED;
            case OWNED -> throw new IllegalStateException("pending authority invariant");
        };
        slots.remove(p.session); return outcome;
    }
    boolean cancel(Pending p) { return cancelOutcome(p) != Cancellation.REJECTED; }
    synchronized boolean abort(Handle h) {
        if (live(h) == null) return false;
        slots.remove(h.session); return true;
    }
    synchronized boolean complete(Handle h) {
        if (live(h) == null || !terminal.equals(h.state)) return false;
        slots.remove(h.session); return true;
    }
    synchronized boolean restart() {
        slots.clear();
        if (retired || generation == limit) { retired = true; return false; }
        generation++; lastSession = 0; return true;
    }
    private boolean advance(Pending p, Phase from, Phase to) {
        Slot s = live(p);
        if (s == null || s.phase != from) return false;
        s.phase = to; return true;
    }
    private Slot live(Handle h) {
        if (h == null || retired || h.generation != generation) return null;
        Slot s = slots.get(h.session);
        return s != null && s.phase == Phase.OWNED && s.handle == h ? s : null;
    }
    private Slot live(Pending p) {
        if (p == null || retired || p.generation != generation) return null;
        Slot s = slots.get(p.session);
        return s != null && s.pending == p && s.ordinal == p.ordinal ? s : null;
    }
}
