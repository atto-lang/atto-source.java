package dev.oreslang.runtime;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Local view of a host-verified external grant. The trusted host supplies a
 * nonblocking snapshot of the currently authenticated binding, or null when
 * freshness is uncertain. No database or network access on scheduler threads.
 * The host must invalidate before replacing a grant or changing placement.
 */
final class TenantExecutionLease {
    record Binding(String tenant, String domain, long incarnation, long revision,
                   String policyDigest, String artifactDigest, long hardwareEpoch,
                   String topology) {
        Binding {
            if (tenant.isBlank() || domain.isBlank() || incarnation <= 0 || revision <= 0
                    || hardwareEpoch <= 0 || !policyDigest.matches("[0-9a-f]{64}")
                    || !artifactDigest.matches("[0-9a-f]{64}")
                    || !java.util.Set.of("shared_process", "separate_process",
                            "dedicated_vm", "dedicated_host").contains(topology)) {
                throw new IllegalArgumentException("invalid tenant binding");
            }
        }
    }

    private final Binding binding;
    private final AtomicReference<Binding> current;
    private final LongSupplier clock;
    private final long issued;
    private final long lifetime;
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final AtomicBoolean claimed = new AtomicBoolean();

    // Remaining lifetime must be capped by both policy and placement evidence.
    TenantExecutionLease(Binding binding, AtomicReference<Binding> current, long remainingNanos) {
        this(binding, current, remainingNanos, System::nanoTime);
    }

    TenantExecutionLease(Binding binding, AtomicReference<Binding> current,
                         long remainingNanos, LongSupplier clock) {
        this.binding = Objects.requireNonNull(binding);
        this.current = Objects.requireNonNull(current);
        this.clock = Objects.requireNonNull(clock);
        if (remainingNanos <= 0) throw new IllegalArgumentException("expired grant");
        lifetime = remainingNanos;
        issued = clock.getAsLong();
    }

    void claim() {
        if (!claimed.compareAndSet(false, true)) throw new SecurityException("lease already bound");
        requireCurrent();
    }

    void revoke() { revoked.set(true); }

    boolean permits() {
        if (!claimed.get() || revoked.get()) return false;
        boolean valid = false;
        try {
            Binding observed = current.get();
            long age = clock.getAsLong() - issued;
            valid = age >= 0 && age < lifetime && binding.equals(observed);
            return valid && !revoked.get();
        } catch (RuntimeException unavailable) {
            return false;
        } finally {
            if (!valid) revoke();
        }
    }

    void requireCurrent() {
        if (!permits()) throw new SecurityException("tenant execution lease unavailable");
    }
}
