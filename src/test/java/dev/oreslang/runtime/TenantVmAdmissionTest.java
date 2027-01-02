package dev.oreslang.runtime;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TenantVmAdmissionTest {
    private static ActorRuntime complete(OresVM vm, byte[] signature) {
        return vm.completeTenantAdmission(signature, IsolatePolicy.developer(),
                ActorRuntime.DispatcherConfig.defaults(), ActorRuntime.TurnExecutor.direct());
    }

    @Test void deniedChallengeCannotFallBackToOrdinaryRuntime() throws Exception {
        var key = TenantGrantTest.key();
        try (var vm = OresVM.create(Runnable::run)) {
            vm.startup();
            byte[] challenge = vm.beginTenantAdmission(key.getPublic(),
                    TenantGrantTest.binding(), TimeUnit.SECONDS.toNanos(30));
            assertThrows(SecurityException.class, () -> complete(vm, null));
            assertThrows(SecurityException.class, () -> complete(vm, TenantGrantTest.sign(key, challenge)));
            assertThrows(IllegalStateException.class, () -> vm.createActorRuntime(
                    IsolatePolicy.developer(), ActorRuntime.DispatcherConfig.defaults(),
                    ActorRuntime.TurnExecutor.direct()));
        }
    }

    @Test void invalidatedBeforeResponseNeverStarts() throws Exception {
        var key = TenantGrantTest.key();
        try (var vm = OresVM.create(Runnable::run)) {
            vm.startup();
            byte[] challenge = vm.beginTenantAdmission(key.getPublic(),
                    TenantGrantTest.binding(), TimeUnit.SECONDS.toNanos(30));
            vm.revokeTenant();
            assertThrows(SecurityException.class, () -> complete(vm, TenantGrantTest.sign(key, challenge)));
        }
    }

    @Test void hostRevocationClosesSpawnAndDrains() throws Exception {
        var key = TenantGrantTest.key();
        try (var vm = OresVM.create(Runnable::run)) {
            vm.startup();
            byte[] challenge = vm.beginTenantAdmission(key.getPublic(),
                    TenantGrantTest.binding(), TimeUnit.SECONDS.toNanos(30));
            var runtime = complete(vm, TenantGrantTest.sign(key, challenge));
            vm.revokeTenant();
            assertThrows(SecurityException.class, () -> runtime.spawnUntrusted(ctx -> {
                throw new AssertionError("revoked tenant entered");
            }));
            vm.revokeTenantAndDrain();
        }
    }
}
