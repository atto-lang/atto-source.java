package dev.oreslang.runtime;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TenantActorRuntimeTest {
    @Test void revokedRuntimeRejectsSpawnBeforeFactoryEntry() {
        var binding = new TenantExecutionLease.Binding("tenant", "domain", 1, 1,
                "a".repeat(64), "b".repeat(64), 5, "shared_process");
        var lease = new TenantExecutionLease(binding, new AtomicReference<>(binding),
                TimeUnit.SECONDS.toNanos(30));
        try (var runtime = ActorRuntime.forTenant(IsolatePolicy.developer(),
                ActorRuntime.DispatcherConfig.defaults(), ActorRuntime.TurnExecutor.direct(),
                ActorRuntime.ControlDispatcher.unavailable(), null, lease)) {
            lease.revoke();
            assertThrows(SecurityException.class, () -> runtime.spawnUntrusted(ctx -> {
                throw new AssertionError("revoked factory entered");
            }));
        }
    }
}
