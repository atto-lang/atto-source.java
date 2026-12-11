package dev.oreslang.compiler.sql;

import java.util.List;
import java.util.Objects;

/** Trusted host reference: one outstanding read, explicit poll/cancel, no inline I/O. */
public final class SqlAsyncReadGateV1 {
    public enum Status { PENDING, READY, CANCELLED, FAILED, STALE }
    public record Ticket(long generation, long serial) { }
    public record Completion(Status status, List<List<Object>> rows) { }
    @FunctionalInterface interface Work { List<List<Object>> run() throws Exception; }
    private final Object owner;
    private final long generation;
    private final SqlAsyncBudgetV1 budget;
    private long serial;
    private Ticket pending;
    private boolean cancelled, finished, retired, closing, closed;
    private Completion completion;

    public SqlAsyncReadGateV1(Object owner, long generation) {
        this(owner, generation, new SqlAsyncBudgetV1(1, 1));
    }
    public SqlAsyncReadGateV1(Object owner, long generation, SqlAsyncBudgetV1 budget) {
        this.budget = Objects.requireNonNull(budget);
        this.owner = Objects.requireNonNull(owner);
        if (generation <= 0) throw new IllegalArgumentException("E_SQL_ASYNC_GENERATION");
        this.generation = generation;
    }
    private void authorize(Object token, long epoch) {
        if (owner != token || generation != epoch) throw new IllegalArgumentException("E_SQL_ASYNC_OWNER");
    }
    synchronized Ticket submit(Object token, long epoch, Work work) {
        authorize(token, epoch);
        Objects.requireNonNull(work);
        if (retired || serial >= Long.MAX_VALUE - 1) throw new IllegalStateException("E_SQL_ASYNC_RETIRED");
        if (pending != null) throw new IllegalStateException("E_SQL_ASYNC_BUSY");
        Ticket ticket = new Ticket(generation, serial + 1);
        if (!budget.acquire(false)) throw new IllegalStateException("E_SQL_ASYNC_BACKPRESSURE");
        serial++;
        pending = ticket;
        try { Thread.startVirtualThread(() -> execute(ticket, work)); }
        catch (RuntimeException | Error failure) { pending = null; retired = true; budget.release(false); throw failure; }
        return ticket;
    }
    /** Admit one terminal cleanup operation only after the outstanding read is consumed. */
    synchronized Ticket submitClose(Object token, long epoch, Work cleanup) {
        Ticket ticket = trySubmitClose(token, epoch, cleanup);
        if (ticket == null) throw new IllegalStateException("E_SQL_ASYNC_BACKPRESSURE");
        return ticket;
    }
    synchronized Ticket trySubmitClose(Object token, long epoch, Work cleanup) {
        authorize(token, epoch);
        Objects.requireNonNull(cleanup);
        if (pending != null) throw new IllegalStateException("E_SQL_ASYNC_BUSY");
        if (closed) throw new IllegalStateException("E_SQL_ASYNC_CLOSED");
        Ticket ticket = new Ticket(generation, Long.MAX_VALUE);
        if (!budget.acquire(true)) return null;
        retired = true;
        closing = true;
        pending = ticket;
        try { Thread.startVirtualThread(() -> execute(ticket, cleanup)); }
        catch (RuntimeException | Error failure) { pending = null; closing = false; budget.release(true); throw failure; }
        return ticket;
    }
    private void execute(Ticket ticket, Work work) {
        Completion result;
        try {
            // Work is trusted and must return the immutable materialized read result.
            result = new Completion(Status.READY, Objects.requireNonNull(work.run()));
        } catch (Throwable failure) {
            result = new Completion(Status.FAILED, List.of());
        }
        synchronized (this) {
            if (ticket != pending || finished) throw new IllegalStateException("unexpected completion");
            if (result.status() == Status.FAILED) retired = true;
            completion = cancelled ? new Completion(Status.CANCELLED, List.of()) : result;
            if (closing) { closed = true; closing = false; }
            finished = true;
        }
    }
    /** Cancellation is logical, not interruption or resource release. */
    public synchronized boolean cancel(Object token, long epoch, Ticket ticket) {
        authorize(token, epoch);
        if (pending == null || pending != ticket || cancelled || finished || closing) return false;
        cancelled = true;
        return true;
    }
    /** Consume exactly once. Credit is retained through work completion and observation. */
    public synchronized Completion poll(Object token, long epoch, Ticket ticket) {
        authorize(token, epoch);
        if (pending == null || pending != ticket) return new Completion(Status.STALE, List.of());
        if (!finished) return new Completion(Status.PENDING, List.of());
        Completion result = completion;
        pending = null; completion = null; cancelled = false; finished = false;
        budget.release(ticket.serial() == Long.MAX_VALUE);
        return result;
    }
    /** Host must close its owned connection separately, off the actor carrier. */
    public synchronized boolean retire(Object token, long epoch) {
        authorize(token, epoch);
        if (pending != null) return false;
        retired = true;
        return true;
    }
}
