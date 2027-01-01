package dev.atto.tenancy;

import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Calls web servers for tenants. Keep it for as long as they need it: closing it ends the calls that are under way, and
 * after that nobody answers them. {@code TenantVmHttp.hpp} in atto-source.llvm says which messages an actor needs for this.
 */
public final class TenantHttp implements AutoCloseable {
    private final TenantVmCore core;
    private final TenantVmCore.Handle handle;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Cleaner.Cleanable cleanable;

    /** This one trusts the system's certificates. */
    public TenantHttp(TenantVmHost host, int lookups) {
        this(host, lookups, null);
    }

    /**
     * @param lookups so many names can be looked up at once, for all tenants
     * @param caFile the certificates to trust, in PEM, in place of the system's, or null
     * @throws ValueRefusedException if there are no certificates in that file
     */
    public TenantHttp(TenantVmHost host, int lookups, Path caFile) {
        if (lookups <= 0) throw new IllegalArgumentException("lookups must be positive");
        core = host.core();
        handle = core.httpNew(host.open(), lookups, caFile == null ? null : caFile.toString());
        if (handle == null) throw new IllegalStateException("the HTTP service could not start");
        cleanable = TenantVmHost.CLEANER.register(this, handle::release);
    }

    /** Whether the core was built with TLS. Without it, every {@code https} call fails. */
    public boolean hasTls() {
        return core.httpHasTls();
    }

    /**
     * Starts an actor of that kind in the tenant, as {@link TenantFiles#open} does.
     *
     * @throws ValueRefusedException if the grant is not valid, or if that kind takes no HTTP calls
     * @throws TenantVmException if the core refused, for example because the tenant has ended
     */
    public TenantActor open(TenantVm vm, int kind, ActorTypes types, HttpGrant grant) {
        if (kind < 0) throw new IllegalArgumentException("negative kind");
        if (closed.get()) throw new IllegalStateException("the HTTP service is closed");
        if (grant.maxOpen() <= 0 || grant.timeoutMs() == 0 || grant.maxBodyBytes() <= 0)
            throw new ValueRefusedException("the grant allows no call at all");
        String[] texts = Stream.of(grant.host(), grant.artifact(), grant.launch(), grant.tenant(), grant.actor(), grant.delegation())
                .flatMap(s -> Stream.of(s.allow(), s.deny())).toArray(String[]::new);
        try {
            TenantVmStatus[] status = new TenantVmStatus[1];
            TenantVmCore.Handle actor = core.httpOpen(
                    handle, vm.open(), kind, types.handle(), texts, grant.maxOpen(), grant.timeoutMs(), grant.maxBodyBytes(), status);
            if (actor == null) throw new TenantVmException("cannot open the HTTP service", status[0]);
            return new TenantActor(core, actor, vm);
        } finally {
            Reference.reachabilityFence(this);
            Reference.reachabilityFence(types);
        }
    }

    /** Ends the calls that are under way, and then answers nobody any more. */
    @Override
    public void close() {
        closed.set(true);
        cleanable.clean();
    }
}
