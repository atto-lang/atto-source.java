package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

final class JavaPoolReceiptTest {
    @TempDir Path directory;

    @Test void failedLaunchCannotPublishASuccessfulDrain() throws Exception {
        var path = directory.resolve("failed.json");
        var layout = new JavaPoolReceipt.Layout(1, 2, 2, path);
        var failure = new IllegalStateException("launch failed");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> JavaPoolReceipt.observe(layout,
                receipt -> { throw failure; })));
        assertTrue(Files.readString(path).contains("\"drained\":false"));
        assertEquals(42, JavaPoolReceipt.observe(null, receipt -> {
            assertNull(receipt);
            return 42;
        }));
    }
    @Test void explicitLayoutRequiresAllCanonicalLimitsAndKeepsUntrustedIndependent() {
        assertNull(JavaPoolReceipt.Layout.read(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> JavaPoolReceipt.Layout.read(Map.of("ATTO_CONTROL_CARRIERS", "2")));
        for (String invalid : new String[]{"0", "01", "+2", " 2", "65", "abc"})
            assertThrows(IllegalArgumentException.class, () -> JavaPoolReceipt.Layout.read(Map.of(
                    "ATTO_CONTROL_CARRIERS", invalid, "ATTO_SHARED_CARRIERS", "3", "ATTO_ISOLATED_CARRIERS", "4")));
        var layout = JavaPoolReceipt.Layout.read(Map.of("ATTO_CONTROL_CARRIERS", "2", "ATTO_SHARED_CARRIERS", "3", "ATTO_ISOLATED_CARRIERS", "4"));
        assertEquals(2, layout.control());
        assertEquals(3, layout.actorConfig().sharedParallelism());
        assertEquals(4, layout.actorConfig().privateParallelism());
        assertEquals(2, layout.actorConfig().untrustedParallelism());
        assertThrows(IllegalArgumentException.class, () -> JavaPoolReceipt.Layout.read(Map.of(
                "ATTO_CONTROL_CARRIERS", "2", "ATTO_SHARED_CARRIERS", "3", "ATTO_ISOLATED_CARRIERS", "4", "ATTO_ROOT_CARRIERS", "2")));
        assertThrows(IllegalArgumentException.class, () -> JavaPoolReceipt.Layout.read(Map.of(
                "ATTO_CONTROL_CARRIERS", "21", "ATTO_SHARED_CARRIERS", "21", "ATTO_ISOLATED_CARRIERS", "21")));
        assertThrows(IllegalArgumentException.class, () -> JavaPoolReceipt.Layout.read(Map.of(
                "ATTO_CONTROL_CARRIERS", "2", "ATTO_SHARED_CARRIERS", "3", "ATTO_ISOLATED_CARRIERS", "4", "ATTO_SCHEDULER_RECEIPT", "relative.json")));
    }
    @Test void receiptRecordsPhysicalWorkersAndRetirementWithoutStartingColdTenant() throws Exception {
        Path file = directory.resolve("receipt.json");
        var layout = new JavaPoolReceipt.Layout(2,3,4,file);
        try (var receipt = new JavaPoolReceipt(layout)) {
            try (OresVM vm = OresVM.createCompiled(layout, receipt)) {
                var actors = vm.createActorRuntime(IsolatePolicy.developer(), layout.actorConfig(), ActorRuntime.TurnExecutor.direct());
                assertEquals(new ActorRuntime.ActorCarrierCounts(0,0,0), actors.startedActorCarriers());
                var sh = actors.<Integer>spawnShared(() -> (message, context) -> context.self().stop());
                var pr = actors.<Integer>spawn(() -> (message, context) -> context.self().stop());
                sh.send(1); pr.send(1);
                sh.done().get(5, TimeUnit.SECONDS); pr.done().get(5, TimeUnit.SECONDS);
                assertEquals(42, vm.rootScheduler().startSync(() -> 42).get(5, TimeUnit.SECONDS));
                var control = vm.executeControl(() -> {});
                control.get(5, TimeUnit.SECONDS);
            }
            receipt.write(true);
        }
        String text = Files.readString(file);
        assertTrue(text.contains("\"configured\":{\"root\":1,\"control\":2,\"shared\":3,\"isolated\":4,\"untrusted\":2}"), text);
        assertTrue(text.contains("\"started\":{\"root\":1,\"control\":2,\"shared\":1,\"isolated\":1,\"untrusted\":0}"), text);
        assertTrue(text.contains("\"drained\":true"), text);
        assertTrue(text.contains("\"queued\":0"), text);
        assertTrue(text.contains("\"reactor_failed\":false"), text);
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> new JavaPoolReceipt(layout));
    }

    @Test void actualQueueRejectionAndNeverStartedDiscardAreDistinctReceipts() throws Exception {
        Path file = directory.resolve("queue.json");
        try (var receipt = new JavaPoolReceipt(new JavaPoolReceipt.Layout(1, 1, 1, file))) {
            var pool = new LocalityCarrierPool(1, 1, Thread.ofPlatform().factory());
            pool.receipt = receipt.pool(JavaPoolReceipt.CONTROL);
            pool.prestartAll();
            var entered = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            try {
                pool.execute(() -> {
                    entered.countDown();
                    try { release.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                pool.execute(() -> fail("discarded task must never run"));
                assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> pool.execute(() -> {}));
                assertEquals(1, pool.shutdownNow().size());
            } finally {
                release.countDown();
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }
            receipt.write(false); // isolated executor test, no VM/reactor receipt
        }
        String text = Files.readString(file);
        assertTrue(text.contains("\"work_items\":1,\"accepted\":2,\"rejected\":1,\"abandoned\":1,\"withdrawn\":0"), text);
        assertTrue(text.contains("\"drained\":false"), text);
    }
}
