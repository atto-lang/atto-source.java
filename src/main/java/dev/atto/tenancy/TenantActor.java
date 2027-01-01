package dev.atto.tenancy;

import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.util.concurrent.CompletableFuture;

/** An actor of one tenant. */
public final class TenantActor implements AutoCloseable {
    /**
     * How a turn ended.
     *
     * @param reply empty unless the status is {@link TenantVmStatus#OK}
     * @param replyLength for {@link TenantVmStatus#REPLY_TOO_LARGE} the capacity that would have been needed. The turn
     *     has already run.
     */
    public record Turn(TenantVmStatus status, byte[] reply, int replyLength) {}

    private final TenantVmCore core;
    private final TenantVmCore.Handle handle;
    private final TenantVm tenant; // so that the garbage collector does not end a tenant whose actor is still in use
    private final Cleaner.Cleanable cleanable;

    TenantActor(TenantVmCore core, TenantVmCore.Handle handle, TenantVm tenant) {
        this.core = core;
        this.handle = handle;
        this.tenant = tenant;
        cleanable = TenantVmHost.CLEANER.register(this, handle::release);
    }

    TenantVmCore.Handle handle() {
        return handle;
    }

    public TenantVm tenant() {
        return tenant;
    }

    /** Runs one turn and blocks until it ends. Both buffers are copied, so the guest never sees memory of the JVM. */
    public Turn call(byte[] input, int replyCapacity) {
        if (replyCapacity < 0) throw new IllegalArgumentException("negative reply capacity");
        try {
            return core.call(handle, input, replyCapacity);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /**
     * Runs one turn without holding a thread. The input is copied before this returns. The future always completes with a
     * turn, also if the tenant ends, and a refused turn completes at once. Cancelling the future does not stop the turn.
     * The turn keeps its tenant from being collected, but closing the tenant still ends it.
     */
    public CompletableFuture<Turn> callAsync(byte[] input) {
        return core.callAsync(this, handle, input);
    }

    /** Lets the mail that is already queued run, then ends the actor. Does not wait. */
    public TenantVmStatus stop() {
        return core.stopActor(handle);
    }

    /** Gives up this reference. The actor itself goes on until it stops or its tenant ends. */
    @Override
    public void close() {
        cleanable.clean();
    }
}
