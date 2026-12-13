package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/** Trusted worker bridge; an operation must stop physical buffer access before
 * returning or throwing. Cancellation intent does not interrupt the worker.
 * A definitively rejected submission may publish an explicit error; abandoning
 * admission fails closed. */
final class ActorIoExecutionV1 {
    @FunctionalInterface interface Operation { void run(ByteBuffer buffer) throws Exception; }
    record Completion(ActorRetirementLedgerV1.Ticket ticket, ByteBuffer buffer, Exception error) {}
    private final ActorRetirementLedgerV1 ledger;
    private final ActorRetirementLedgerV1.Ticket ticket;
    private final AtomicBoolean started = new AtomicBoolean();
    private ByteBuffer buffer;

    ActorIoExecutionV1(ActorRetirementLedgerV1 ledger, ActorRetirementLedgerV1.Ticket handler, int bytes) {
        this.ledger = ledger;
        var admitted=ledger.allocate_io(handler,bytes);
        buffer=admitted.buffer();
        ticket=admitted.ticket();
    }
    boolean request_cancel() { return ledger.request_cancel(ticket); }
    // Shares the once-only gate; a late worker cannot access the buffer.
    Completion fail_submission(Exception error) {
        if (error == null) throw new NullPointerException("submission error");
        return run(buffer -> { throw error; });
    }
    Completion run(Operation operation) {
        if (operation == null) throw new NullPointerException("operation");
        if (!started.compareAndSet(false, true)) throw new IllegalStateException("already started");
        var owned = buffer;
        buffer = null;
        Exception error = null;
        try { operation.run(owned); } catch (Exception e) { error = e; }
        // Fatal Errors fail closed. No fabricated physical completion.
        var result = new Completion(ticket, owned, error);
        ledger.complete_io(ticket);
        return result;
    }
}
