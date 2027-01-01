package dev.atto.tenancy;

import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Reads and writes files for tenants. Keep it for as long as they need it: after it is closed, nobody answers them, and a
 * tenant that still has a request open never ends by {@link TenantVm#beginShutdown}. {@code TenantVmFiles.hpp} in
 * atto-source.llvm says which messages an actor needs for this.
 */
public final class TenantFiles implements AutoCloseable {
    private final TenantVmCore core;
    private final TenantVmCore.Handle handle;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Cleaner.Cleanable cleanable;

    /** @param threads they do the work for all tenants. Each tenant gets one of them at most for each grant. */
    public TenantFiles(TenantVmHost host, int threads) {
        if (threads <= 0) throw new IllegalArgumentException("threads must be positive");
        core = host.core();
        handle = core.filesNew(host.open(), threads);
        if (handle == null) throw new IllegalStateException("the file service could not start");
        cleanable = TenantVmHost.CLEANER.register(this, handle::release);
    }

    /**
     * Starts an actor of that kind in the tenant. None of its guest code runs: this service answers its messages. Nothing
     * in the tenant can use it until an actor is told about it, with {@link ActorTypes#arguments(int, String, java.util.List)}
     * or {@link ActorTypes#message(int, String, java.util.List)}. {@link TenantActor#stop} takes the grant back.
     *
     * @throws ValueRefusedException if the grant is not valid, or if that kind takes no requests for files
     * @throws TenantVmException if the core refused, for example because the tenant has ended
     */
    public TenantActor open(TenantVm vm, int kind, ActorTypes types, FileGrant grant) {
        if (kind < 0) throw new IllegalArgumentException("negative kind");
        if (closed.get()) throw new IllegalStateException("the file service is closed");
        String[] texts = Stream.concat(Stream.of(grant.root().toString()),
                Stream.of(grant.host(), grant.artifact(), grant.launch(), grant.tenant(), grant.actor(), grant.delegation())
                        .flatMap(s -> Stream.of(s.allowRead(), s.allowWrite(), s.denyRead(), s.denyWrite()))).toArray(String[]::new);
        try {
            TenantVmStatus[] status = new TenantVmStatus[1];
            TenantVmCore.Handle actor = core.filesOpen(handle, vm.open(), kind, types.handle(), texts, grant.maxWrittenBytes(), status);
            if (actor == null) throw new TenantVmException("cannot open files", status[0]);
            return new TenantActor(core, actor, vm);
        } finally {
            Reference.reachabilityFence(this);
            Reference.reachabilityFence(types);
        }
    }

    /** Waits for what is being read or written, and then answers nobody any more. */
    @Override
    public void close() {
        closed.set(true);
        cleanable.clean();
    }
}
