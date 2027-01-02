package dev.atto.tenancy;

import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/** One tenant: its own memory, actors and limits. */
public final class TenantVm implements AutoCloseable {
    private final TenantVmCore core;
    private final TenantVmCore.Handle handle;
    private final AtomicBoolean closed = new AtomicBoolean(); // the handle itself stays open while an actor uses it
    private final Cleaner.Cleanable cleanable;

    TenantVm(TenantVmCore core, TenantVmCore.Handle handle) {
        this.core = core;
        this.handle = handle;
        // Also for a tenant that nobody can reach any more: the C API would let it run on.
        cleanable = TenantVmHost.CLEANER.register(this, () -> {
            core.kill(handle);
            handle.release();
        });
    }

    /**
     * @param kind index of the actor kind in the guest library
     * @throws TenantVmException if the core refused, for example because the tenant is over its quota
     */
    public TenantActor spawn(int kind) {
        if (kind < 0) throw new IllegalArgumentException("negative kind");
        TenantVmStatus[] status = new TenantVmStatus[1];
        TenantVmCore.Handle actor = core.spawn(open(), kind, status);
        if (actor == null) throw new TenantVmException("cannot start an actor of kind " + kind, status[0]);
        return new TenantActor(core, actor, this);
    }

    /**
     * Gives its actors the code of another guest. They keep their references, their waiting messages and the state of their
     * last turn. Going back to the earlier guest is another upgrade. {@code next} may be closed afterwards.
     *
     * <p>If an actor's messages changed, its old code first handles what waits for it, up to the last message that
     * {@code next} does not take. Meanwhile a call gets {@link TenantVmStatus#INTERFACE_CHANGED} for a message that
     * {@code next} does not take, and {@link TenantVmStatus#MAILBOX_FULL} for one that only {@code next} takes. Afterwards
     * those actors need the {@link ActorTypes} of {@code next}.
     *
     * @param patience no turn of this tenant starts from now on, and this blocks up to so long for those that run and for
     *     old messages. Other tenants do not wait
     * @throws TenantVmException if the core refused. The tenant then goes on with the code it had. The status is
     *     {@link TenantVmStatus#BUSY} if a turn did not end in time
     */
    public TenantUpgrade upgrade(TenantGuest next, Duration patience) {
        if (patience.isNegative() || patience.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) throw new IllegalArgumentException("bad patience " + patience);
        try {
            return core.upgrade(open(), next.handle, (int) patience.toMillis());
        } finally {
            Reference.reachabilityFence(next);
            Reference.reachabilityFence(this); // as in waitClosed
        }
    }

    /** What it has used so far. Still answers after the tenant has ended, and can wait for a moment while it ends. */
    public TenantUsage usage() {
        try {
            return core.usage(open());
        } finally {
            Reference.reachabilityFence(this); // as in waitClosed
        }
    }

    /**
     * Blocks until the tenant has nothing to do, or has ended: no turn runs, no message waits, and no request is open at a
     * service. False if that takes longer than the timeout.
     */
    public boolean waitIdle(Duration timeout) {
        if (timeout.isNegative() || timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) throw new IllegalArgumentException("bad timeout " + timeout);
        try {
            return core.waitIdle(open(), (int) timeout.toMillis());
        } finally {
            Reference.reachabilityFence(this); // as in waitClosed
        }
    }

    /** Ends the tenant now, also in the middle of a turn. Does not wait. */
    public TenantVmStatus kill() {
        return core.kill(open());
    }

    /** Lets the mail that is already queued run, then ends the tenant. Does not wait. */
    public TenantVmStatus beginShutdown() {
        return core.beginShutdown(open());
    }

    /** Blocks until the tenant has ended, its memory is gone, and no thread can be inside it. */
    public TenantVmEnd waitClosed() {
        try {
            return core.waitClosed(open());
        } finally {
            Reference.reachabilityFence(this); // or the garbage collector could kill a tenant that is shutting down
        }
    }

    /** Kills the tenant if it still runs. Does not wait. Calls to its actors then report that it ended. */
    @Override
    public void close() {
        closed.set(true);
        cleanable.clean();
    }

    TenantVmCore.Handle open() {
        if (closed.get()) throw new IllegalStateException("the tenant is closed");
        return handle;
    }
}
