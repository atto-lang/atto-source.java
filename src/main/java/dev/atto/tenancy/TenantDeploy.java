package dev.atto.tenancy;

import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code atto deploy} for tenants: an operator gives running tenants another guest library, step by step, and back again if it
 * fails. {@code docs/ATTO_DEPLOY_CONTROL_V1.md} in atto-source.llvm says what the operator can do. Which tenants try a version
 * follows from the version and the tenant's name, so it is the same in every process.
 */
public final class TenantDeploy implements AutoCloseable {
    private final TenantVmCore core;
    private final TenantVmCore.Handle handle;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Cleaner.Cleanable cleanable;

    /** @throws ValueRefusedException if the endpoint or the store cannot be used. It says why. */
    public TenantDeploy(TenantVmHost host, DeployOptions options) {
        core = host.core();
        TenantVmStatus[] status = new TenantVmStatus[1];
        handle = core.deployNew(host.open(), text(options.socket()), options.service(), text(options.store()), options.build(), status);
        if (handle == null) throw new TenantVmException("cannot open the deploy endpoint", status[0]);
        cleanable = TenantVmHost.CLEANER.register(this, handle::release);
    }

    private static String text(Path path) {
        return path == null ? null : path.toString();
    }

    /**
     * A program that tenants run, under the name that the operator gives as {@code --cohort}. Call this before its first tenant.
     * With a store, its tenants start on the version that was promoted last.
     *
     * @return why that version cannot be used, if so. Then its tenants start on {@code builtIn}, so this is a warning for the log.
     * @throws ValueRefusedException if the name or the program cannot be used. It says why.
     */
    public Optional<String> offer(String name, TenantGuest builtIn) {
        Objects.requireNonNull(name);
        checkOpen();
        try {
            return Optional.ofNullable(core.deployOffer(handle, name, builtIn.handle));
        } finally {
            Reference.reachabilityFence(this);
            Reference.reachabilityFence(builtIn);
        }
    }

    /**
     * As {@link TenantVmHost#open(String, TenantGuest, TenantLimits)}, with the version of that program that this tenant should
     * run now. Do not use {@link TenantVm#upgrade} on it.
     *
     * @throws TenantVmException if the core refused, for example because the tenant is already open
     */
    public TenantVm open(String program, String tenantId, TenantLimits limits) {
        Objects.requireNonNull(program);
        Objects.requireNonNull(tenantId);
        checkOpen();
        try {
            TenantVmStatus[] status = new TenantVmStatus[1];
            TenantVmCore.Handle vm = core.deployOpen(handle, program, tenantId, limits, status);
            if (vm == null) throw new TenantVmException("cannot open tenant " + tenantId + " of " + program, status[0]);
            return new TenantVm(core, vm);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /**
     * Answers one request of the operator, if it comes in that time, and goes on with what is under way. So call it again and
     * again, from a platform thread that does nothing else. A tenant with long turns can hold it up for two seconds.
     *
     * @return false if the socket failed
     */
    public boolean poll(Duration timeout) {
        if (timeout.isNegative() || timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0)
            throw new IllegalArgumentException("bad timeout " + timeout);
        checkOpen();
        try {
            return core.deployPoll(handle, (int) timeout.toMillis());
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /**
     * With a store: this process is healthy. After three starts without this, promoted versions are not used any more.
     *
     * @return false if that could not be written down, or there is no store
     */
    public boolean started() {
        checkOpen();
        try {
            return core.deployStarted(handle);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /** Removes the socket, as soon as no thread is in {@link #poll}. The tenants go on. */
    @Override
    public void close() {
        closed.set(true);
        cleanable.clean();
    }

    private void checkOpen() {
        if (closed.get()) throw new IllegalStateException("the deploy endpoint is closed");
    }
}
