package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

/** Directed implementation witness for the two-task exclusive lease reference. */
@Timeout(30)
final class TwoTaskMutexRetirementTest {
    @Test void cancelledOwnerCannotReleaseSuccessorGuard() throws Exception {
        var mutex = OresMutex.shared(new int[] {0});
        var old = new AtomicReference<OresMutex.Guard<int[]>>();
        var entered = new CountDownLatch(1);
        var exit = new CountDownLatch(1);
        var denied = new CountDownLatch(1);
        var retry = new OresFuture<Integer>();
        try (var scheduler = new OresScheduler(2)) {
            TaskHandle<Integer> owner = scheduler.startTracked(resume -> {
                var guard = mutex.tryLock().orElseThrow();
                old.set(guard);
                guard.value()[0] = 17;
                entered.countDown();
                // Host-only fixture: simulate a running native turn.
                if (!exit.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("owner exit barrier timed out");
                }
                return OresScheduler.done(1);
            });
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertTrue(owner.cancel("owner revoked"));
                assertFalse(owner.getDone().isDone());
                assertFalse(old.get().released());

                TaskHandle<Integer> successor = scheduler.startTracked(new OresScheduler.Task<>() {
                    private boolean attempted;
                    @Override public OresScheduler.Step<Integer> resume(OresScheduler.Resume resume) {
                        if (!attempted) {
                            attempted = true;
                            assertTrue(mutex.tryLock().isEmpty(),
                                    "cancellation request must not return a running owner's permit");
                            denied.countDown();
                            return OresScheduler.await(retry);
                        }
                        var current = mutex.tryLock().orElseThrow();
                        try {
                            assertThrows(IllegalStateException.class, old.get()::release);
                            assertThrows(IllegalStateException.class, old.get()::fail);
                            assertThrows(IllegalStateException.class, old.get()::value);
                            assertFalse(current.released());
                            assertFalse(mutex.isPoisoned());
                            assertEquals(0, current.value()[0]);
                            current.value()[0] = 29;
                            return OresScheduler.done(29);
                        } finally {
                            current.release();
                        }
                    }
                });

                assertTrue(denied.await(3, TimeUnit.SECONDS));
                assertFalse(old.get().released());
                exit.countDown();
                var retired = assertInstanceOf(TaskHandle.Cancelled.class,
                        owner.getDone().get(4, TimeUnit.SECONDS));
                assertEquals("owner revoked", retired.reason());
                assertTrue(old.get().released());
                assertTrue(mutex.isPoisoned(), "abandoned mutable guard must poison");
                assertEquals(java.util.List.of(), owner.cleanupFailures().get(3, TimeUnit.SECONDS));
                mutex.recover(value -> { value[0] = 0; return null; });
                retry.completeFromRuntime(1);
                assertEquals(29, successor.result().get(4, TimeUnit.SECONDS));
                assertInstanceOf(TaskHandle.Success.class,
                        successor.getDone().get(4, TimeUnit.SECONDS));
                assertEquals(java.util.List.of(), successor.cleanupFailures().get(3, TimeUnit.SECONDS));

                var finalGuard = mutex.tryLock().orElseThrow();
                try {
                    assertEquals(29, finalGuard.value()[0]);
                    assertFalse(mutex.isPoisoned());
                } finally {
                    finalGuard.release();
                }
            } finally {
                exit.countDown();
                retry.completeFromRuntime(1);
            }
        }
    }
    @Test void immediateSameFrameReuseLocalAndShared() {
        for (OresMutex.Lock<int[]> mutex : java.util.List.of(
                OresMutex.local(new int[] {0}), OresMutex.shared(new int[] {0}))) {
            for (int i=0; i<256; i++) {
                var first = mutex.lockAsync();
                assertTrue(first.isDone(), "ready acquisition must not force suspension");
                var old = first.join();
                try (old) {
                    old.value()[0]++;
                    assertTrue(mutex.tryLock().isEmpty());
                }
                assertTrue(old.released());
                assertThrows(IllegalStateException.class, old::value);
                var next = mutex.lockAsync();
                assertTrue(next.isDone(), "same-frame reacquisition must be ready");
                try (var current = next.join()) {
                    assertEquals(2*i+1,current.value()[0]);
                    // Root-host release is idempotent, never releases a successor.
                    old.release();
                    assertFalse(current.released());
                    assertTrue(mutex.tryLock().isEmpty());
                    current.value()[0]++;
                }
                assertFalse(mutex.isPoisoned());
            }
            try (var finalGuard = mutex.tryLock().orElseThrow()) {
                assertEquals(512, finalGuard.value()[0]);
            }
        }
    }

}
