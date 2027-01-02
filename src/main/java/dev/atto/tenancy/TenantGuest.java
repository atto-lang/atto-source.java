package dev.atto.tenancy;

import java.lang.ref.Cleaner;

/** A guest library that was admitted. Tenants opened from it keep it loaded. */
public final class TenantGuest implements AutoCloseable {
    final TenantVmCore.Handle handle;
    private final Cleaner.Cleanable cleanable;

    TenantGuest(TenantVmCore.Handle handle) {
        this.handle = handle;
        cleanable = TenantVmHost.CLEANER.register(this, handle::release);
    }

    @Override
    public void close() {
        cleanable.clean();
    }
}
