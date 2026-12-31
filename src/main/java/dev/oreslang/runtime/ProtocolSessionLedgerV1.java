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
    private enum Phase { OWNED, PREPARED, ADMITTED, COMMITTED, REPLY_READY }
    enum PrepareKind { PREPARED, INVALID_AUTHORITY, INVALID_TRANSITION, RETIRED_ORDINAL }
    record Preparation(PrepareKind kind, Pending ticket) { }
    enum StageReply { STAGED, ALREADY_STAGED, NOT_COMMITTED, WRONG_REPLY, INVALID_AUTHORITY }
    enum ClaimKind { CLAIMED, PENDING, INVALID_AUTHORITY }
    record ClaimReply(ClaimKind kind, Handle handle) { }
    enum AwaitSettlement { NOT_ADMITTED, OUTCOME_UNKNOWN, COMMITTED, DISCARDED_REPLY, INVALID_AUTHORITY }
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
        private final boolean arbitrated;
        private Pending(long session, long generation, long ordinal, Rule rule, boolean arbitrated) {
            this.session = session; this.generation = generation;
            this.ordinal = ordinal; this.rule = rule; this.arbitrated = arbitrated;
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
        return Optional.ofNullable(prepareMode(handle, request, false).ticket());
    }
    synchronized Preparation prepareOutcome(Handle handle, String request) {
        return prepareMode(handle, request, false);
    }
    synchronized Preparation prepareArbitrated(Handle handle, String request) {
        return prepareMode(handle, request, true);
    }
    private Preparation prepareMode(Handle handle, String request, boolean arbitrated) {
        Slot s = live(handle);
        if (s == null) return new Preparation(PrepareKind.INVALID_AUTHORITY, null);
        Rule r = rules.get(new Key(handle.state, request));
        if (r == null) return new Preparation(PrepareKind.INVALID_TRANSITION, null);
        if (s.ordinal == limit) {
            slots.remove(handle.session);
            return new Preparation(PrepareKind.RETIRED_ORDINAL, null);
        }
        var p = new Pending(handle.session, generation, ++s.ordinal, r, arbitrated);
        s.handle = null; s.pending = p; s.phase = Phase.PREPARED;
        return new Preparation(PrepareKind.PREPARED, p);
    }
    synchronized boolean admit(Pending p) { return advance(p, Phase.PREPARED, Phase.ADMITTED); }
    synchronized boolean commit(Pending p) { return advance(p, Phase.ADMITTED, Phase.COMMITTED); }
    synchronized Optional<Handle> reply(Pending p, Object response) {
        Slot s = live(p);
        if (s == null || p.arbitrated || s.phase != Phase.COMMITTED || response == null || response.getClass() != p.rule.reply())
            return Optional.empty();
        var h = new Handle(p.session, generation, p.rule.to());
        s.pending = null; s.handle = h; s.phase = Phase.OWNED;
        return Optional.of(h);
    }
    synchronized Cancellation cancelOutcome(Pending p) {
        Slot s = live(p);
        if (s == null || p.arbitrated) return Cancellation.REJECTED;
        var outcome = switch (s.phase) {
            case PREPARED -> Cancellation.NOT_ADMITTED;
            case ADMITTED -> Cancellation.OUTCOME_UNKNOWN;
            case COMMITTED -> Cancellation.COMMITTED;
            case OWNED, REPLY_READY -> throw new IllegalStateException("pending authority invariant");
        };
        slots.remove(p.session); return outcome;
    }
    /** Trusted reply descriptor only: no payload, authentication or physical acknowledgment. */
    synchronized StageReply stageReply(Pending p, Class<?> descriptor) {
        Slot s = live(p);
        if (s == null || !p.arbitrated) return StageReply.INVALID_AUTHORITY;
        if (descriptor != p.rule.reply()) return StageReply.WRONG_REPLY;
        if (s.phase == Phase.REPLY_READY) return StageReply.ALREADY_STAGED;
        if (s.phase != Phase.COMMITTED) return StageReply.NOT_COMMITTED;
        s.phase = Phase.REPLY_READY;
        return StageReply.STAGED;
    }
    synchronized ClaimReply claimReply(Pending p) {
        Slot s = live(p);
        if (s == null || !p.arbitrated) return new ClaimReply(ClaimKind.INVALID_AUTHORITY, null);
        if (s.phase != Phase.REPLY_READY) return new ClaimReply(ClaimKind.PENDING, null);
        var h = new Handle(p.session, generation, p.rule.to());
        s.pending = null; s.handle = h; s.phase = Phase.OWNED;
        return new ClaimReply(ClaimKind.CLAIMED, h);
    }
    synchronized AwaitSettlement settleAwait(Pending p) {
        Slot s = live(p);
        if (s == null || !p.arbitrated) return AwaitSettlement.INVALID_AUTHORITY;
        var result = switch (s.phase) {
            case PREPARED -> AwaitSettlement.NOT_ADMITTED;
            case ADMITTED -> AwaitSettlement.OUTCOME_UNKNOWN;
            case COMMITTED -> AwaitSettlement.COMMITTED;
            case REPLY_READY -> AwaitSettlement.DISCARDED_REPLY;
            case OWNED -> throw new IllegalStateException("pending authority invariant");
        };
        slots.remove(p.session);
        return result;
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
