package dev.oreslang.runtime;

import java.util.Objects;
import java.util.function.Function;

/** Host-only admission candidate; no SQLite provider or guest import is enabled. */
public final class SqliteOwnedGateV1<T> {
    public enum Status { OK, FOREIGN, RETIRED, BUSY, STALE, CANCELLED, EXHAUSTED }
    public record Result<R>(Status status, R value) {}
    /** Created only by the trusted runtime, never from guest-supplied identities. */
    public static final class Owner {
        private final long tenant, actor, incarnation;
        public Owner(long tenant, long actor, long incarnation) {
            if (tenant <= 0 || actor <= 0 || incarnation <= 0) throw new IllegalArgumentException("owner identity");
            this.tenant = tenant; this.actor = actor; this.incarnation = incarnation;
        }
    }
    public static final class Ticket {
        private final long id;
        private Ticket(long id) { this.id = id; }
    }
    private final Owner owner;
    private T store;
    private Ticket flight;
    private long next = 1;
    private boolean cancelled, inside;
    public SqliteOwnedGateV1(Owner owner, T store) {
        this.owner = Objects.requireNonNull(owner);
        this.store = Objects.requireNonNull(store);
    }
    private Status check(Owner caller) {
        if (caller != owner) return Status.FOREIGN;
        if (store == null) return Status.RETIRED;
        if (inside) return Status.BUSY;
        return Status.OK;
    }
    private Status ticket(Owner caller, Ticket supplied) {
        Status s = check(caller);
        if (s != Status.OK) return s;
        return supplied != null && flight == supplied ? Status.OK : Status.STALE;
    }
    private static <R> Result<R> fail(Status s) { return new Result<>(s, null); }
    /** Trusted synchronous callback only; never pass a guest callback or hold a loan across await. */
    public synchronized <R> Result<R> withStore(Owner caller, Function<T, R> action) {
        Status s = check(caller);
        if (s != Status.OK) return fail(s);
        inside = true;
        try { return new Result<>(Status.OK, action.apply(store)); }
        finally { inside = false; }
    }
    public synchronized Result<Ticket> begin(Owner caller) {
        Status s = check(caller);
        if (s != Status.OK) return fail(s);
        if (flight != null) return fail(Status.BUSY);
        if (next == Long.MAX_VALUE) return fail(Status.EXHAUSTED);
        flight = new Ticket(next++); cancelled = false;
        return new Result<>(Status.OK, flight);
    }
    public synchronized Status cancel(Owner caller, Ticket supplied) {
        Status s = ticket(caller, supplied);
        if (s == Status.OK) cancelled = true;
        return s;
    }
    /** Trusted transport calls only after retirement; settle authenticates complete durable identity. */
    public synchronized <R> Result<R> finish(Owner caller, Ticket supplied, Function<T, R> settle) {
        Status s = ticket(caller, supplied);
        if (s != Status.OK) return fail(s);
        flight = null;
        if (cancelled) return fail(Status.CANCELLED);
        return withStore(caller, settle);
    }
    /** Provider cleanup and external transport credit remain the runtime's responsibility. */
    public synchronized Result<T> retire(Owner caller) {
        Status s = check(caller);
        if (s != Status.OK) return fail(s);
        T retired = store; store = null; flight = null;
        return new Result<>(Status.OK, retired);
    }
}
