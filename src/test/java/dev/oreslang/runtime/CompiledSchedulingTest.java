package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
final class CompiledSchedulingTest {
    @Test
    void defaultLimitsRespectCpuQuotaAndExplicitLayout() {
        assertEquals(1, CompiledScheduling.defaultLimit(1, 4));
        assertEquals(2, CompiledScheduling.defaultLimit(4, 1));
        assertEquals(3, CompiledScheduling.defaultLimit(3, 9));
        assertEquals(10, CompiledScheduling.defaultLimit(64, 32));
        var layout = new JavaPoolReceipt.Layout(2, 12, 1, null);
        assertEquals(layout.actorConfig(), CompiledScheduling.parse(new String[0]).actorConfig(layout));
    }

    @Test
    void policyIsVmLocalAndPreservesOperatorOptions() {
        var a = CompiledScheduling.parse(new String[]{"--scheduler=3", "--service-name=orders"});
        var b = CompiledScheduling.parse(new String[]{"--scheduler-mode=round-robin"});
        assertEquals(List.of("--service-name=orders"), a.remaining());
        try (var first = OresVM.createCompiled(null, null, a);
             var second = OresVM.createCompiled(null, null, b)) {
            assertEquals(CompiledScheduling.Mode.WORK_STEALING, first.schedulerMode());
            assertEquals(CompiledScheduling.Mode.ROUND_ROBIN, second.schedulerMode());
            assertEquals(CompiledScheduling.Mode.AUTO, CompiledScheduling.parse(new String[0]).mode());
        }
    }

    @Test
    void rejectBeforeMainAndKeepAllThreeSingleSpaceSpellingsEquivalent() {
        for (String[] args : List.of(new String[]{"--scheduler=auto", "--scheduler-mode=0"},
                new String[]{"--scheduler-mode="}, new String[]{"--scheduler=1"},
                new String[]{"--report-scheduler", "--report-scheduler"},
                new String[]{"--max-threads-per-space=01"}, new String[]{"--mode=single-threaded,"})) {
            assertThrows(IllegalArgumentException.class, () ->
                    CompiledActorGuest.runScalar(args, host -> fail("unexpected guest execution")));
        }
        for (String arg : List.of("--single-threaded", "--max-threads-per-space=1", "--mode=single-threaded")) {
            var settings = CompiledScheduling.parse(new String[]{arg});
            assertTrue(settings.singleThreaded());
            try (var vm = OresVM.createCompiled(null, null, settings)) {
                assertEquals(1, vm.controlParallelism());
                assertEquals(1, vm.rootCarrierCount());
            }
            assertThrows(IllegalArgumentException.class, () -> CompiledActorGuest.run(
                    new String[]{arg}, List.of(), host -> fail("unexpected guest execution"), ""));
        }
    }

    @Test
    void busyHomeMakesPlacementAndPhysicalStealingObservable() throws Exception {
        for (var mode : List.of(CompiledScheduling.Mode.ROUND_ROBIN, CompiledScheduling.Mode.WORK_STEALING)) {
            var pool = new LocalityCarrierPool(2, 8, Thread.ofPlatform().daemon().factory(), mode);
            var release = new CountDownLatch(1);
            try {
                assertEquals(2, pool.prestartAll());
                var busy = new CountDownLatch(1);
                var home = new AtomicInteger(-1);
                pool.execute(() -> {
                    home.set(pool.currentSlot());
                    busy.countDown();
                    try { release.await(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                });
                assertTrue(busy.await(5, TimeUnit.SECONDS));
                var peer = new java.util.concurrent.CompletableFuture<Integer>();
                pool.executeNear(() -> peer.complete(pool.currentSlot()), home.get());
                assertNotEquals(home.get(), peer.get(5, TimeUnit.SECONDS).intValue());
                boolean steal = mode == CompiledScheduling.Mode.WORK_STEALING;
                assertEquals(steal ? 1 : 0, pool.stats().preferredPlacements());
                assertEquals(steal ? 1 : 2, pool.stats().sharedPlacements());
                assertEquals(steal ? 1 : 0, pool.stats().steals());
            } finally {
                release.countDown();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }
}
