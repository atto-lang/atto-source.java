package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class ExecutionAffineStdioRuntimeTest {
    private static void eventually(java.util.function.BooleanSupplier ready) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < until) Thread.sleep(1);
        assertTrue(ready.getAsBoolean());
    }
    @Test void oneCarrierProgressAndOwnedCancellationWhileSinkBlocked() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        StringBuilder out = new StringBuilder();
        Writer sink = new Writer() {
            @Override public void write(char[] c, int offset, int count) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt(); throw new IOException(error);
                }
                out.append(c, offset, count);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(sink));
             OresScheduler scheduler = new OresScheduler(1)) {
            try {
                String frame = "x".repeat(65_536);
                for (int i = 0; i < 64; i++) logs.admitBuffered(frame).get(2, TimeUnit.SECONDS);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                AtomicInteger turns = new AtomicInteger();
                AtomicReference<ExecutionContext> owner = new AtomicReference<>();
                OresFuture<Integer> kept = scheduler.start(resume -> {
                    if (turns.getAndIncrement() == 0) {
                        owner.set(OresScheduler.currentExecutionContext());
                        return OresScheduler.stdioAdmission(logs, "KEEP");
                    }
                    assertSame(owner.get(), OresScheduler.currentExecutionContext());
                    assertNull(resume.failure());
                    return OresScheduler.done(42);
                });
                eventually(() -> logs.pendingAdmissionCount() == 1);
                TaskHandle<Integer> dropped = scheduler.startTracked(resume ->
                        OresScheduler.stdioAdmission(logs, "DROP"));
                eventually(() -> logs.pendingAdmissionCount() == 2);
                assertEquals(7, scheduler.startSync(() -> 7).get(2, TimeUnit.SECONDS));
                assertTrue(dropped.cancel("retire pending output"));
                dropped.getDone().get(5, TimeUnit.SECONDS);
                eventually(() -> logs.pendingAdmissionCount() == 1);
                assertEquals(1, turns.get());
                release.countDown();
                assertEquals(42, kept.get(5, TimeUnit.SECONDS));
                logs.flushAsync().get(5, TimeUnit.SECONDS);
                assertEquals(2, turns.get());
                assertEquals(64L * 65_536 + 4, out.length());
                assertTrue(out.toString().endsWith("KEEP"));
            } finally { release.countDown(); }
        }
    }
    @Test void repeatedAdmissionResumesSameExecutionOnFreshDispatchAndNotSinkThread() throws Exception {
        StringWriter out = new StringWriter();
        AtomicReference<Thread> sinkThread = new AtomicReference<>();
        Writer sink = new Writer() {
            @Override public void write(char[] c, int offset, int count) {
                sinkThread.set(Thread.currentThread());
                out.write(c, offset, count);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(sink));
             OresScheduler scheduler = new OresScheduler(1)) {
            AtomicInteger turns = new AtomicInteger();
            AtomicReference<ExecutionContext> owner = new AtomicReference<>();
            java.util.concurrent.atomic.AtomicLong prior = new java.util.concurrent.atomic.AtomicLong();
            OresFuture<Integer> result = scheduler.start(resume -> {
                int pc = turns.getAndIncrement();
                long dispatch = OresScheduler.currentDispatchId();
                assertNotEquals(0L, dispatch);
                if (pc == 0) {
                    assertTrue(resume.initial());
                    owner.set(OresScheduler.currentExecutionContext());
                } else {
                    assertFalse(resume.initial());
                    assertSame(owner.get(), OresScheduler.currentExecutionContext());
                    assertNull(resume.failure());
                    assertNotEquals(prior.get(), dispatch);
                    assertNotSame(sinkThread.get(), Thread.currentThread());
                }
                prior.set(dispatch);
                if (pc < 128) return OresScheduler.stdioAdmission(logs, "x");
                return OresScheduler.done(42);
            });
            assertEquals(42, result.get(5, TimeUnit.SECONDS));
            logs.flushAsync().get(5, TimeUnit.SECONDS);
            assertEquals(129, turns.get());
            assertEquals("x".repeat(128), out.toString());
        }
    }

    @Test void pendingAdmissionSinkFailureResumesOwnerExactlyOnce() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        Writer sink = new Writer() {
            @Override public void write(char[] c, int offset, int count) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt(); throw new IOException(error);
                }
                throw new IOException("deliberate sink failure");
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(sink));
        try (OresScheduler scheduler = new OresScheduler(1)) {
            try {
                String frame = "x".repeat(65_536);
                for (int i = 0; i < 64; i++) logs.admitBuffered(frame).get(2, TimeUnit.SECONDS);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                AtomicInteger turns = new AtomicInteger();
                AtomicReference<ExecutionContext> owner = new AtomicReference<>();
                OresFuture<Integer> result = scheduler.start(resume -> {
                    if (turns.getAndIncrement() == 0) {
                        owner.set(OresScheduler.currentExecutionContext());
                        return OresScheduler.stdioAdmission(logs, "NEVER");
                    }
                    assertSame(owner.get(), OresScheduler.currentExecutionContext());
                    assertInstanceOf(IllegalStateException.class, resume.failure());
                    return OresScheduler.done(42);
                });
                eventually(() -> logs.pendingAdmissionCount() == 1);
                assertEquals(7, scheduler.startSync(() -> 7).get(2, TimeUnit.SECONDS));
                release.countDown();
                assertEquals(42, result.get(5, TimeUnit.SECONDS));
                assertEquals(2, turns.get());
                assertEquals(0, logs.pendingAdmissionCount());
            } finally { release.countDown(); }
        } finally {
            assertThrows(IllegalStateException.class, logs::close);
        }
    }

    @Test void immediateAdmissionKeepsOrdinaryExecutionOnItsCurrentDispatch() throws Exception {
        StringWriter out = new StringWriter();
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(out));
             OresScheduler scheduler = new OresScheduler(1)) {
            AtomicInteger turns = new AtomicInteger();
            OresFuture<Integer> result = scheduler.start(resume -> {
                turns.incrementAndGet();
                long dispatch = OresScheduler.currentDispatchId();
                for (int n=0; n<128; n++) {
                    assertTrue(logs.tryAdmitImmediate("x"));
                    assertEquals(dispatch, OresScheduler.currentDispatchId());
                }
                return OresScheduler.done(42);
            });
            assertEquals(42, result.get(5, TimeUnit.SECONDS));
            assertEquals(1, turns.get());
            logs.flushAsync().get(5, TimeUnit.SECONDS);
            assertEquals("x".repeat(128), out.toString());
        }
    }

    @Test void fastPathCannotOvertakePendingAdmissionAndKeepsZeroByteQuota() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        StringBuilder out = new StringBuilder();
        Writer sink = new Writer() {
            @Override public void write(char[] c, int offset, int count) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt(); throw new IOException(error);
                }
                out.append(c, offset, count);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(sink));
             OresScheduler scheduler = new OresScheduler(1)) {
            try {
                assertTrue(logs.tryAdmitImmediate("A"));
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (int n=0; n<1023; n++) assertTrue(logs.tryAdmitImmediate(""));
                assertFalse(logs.tryAdmitImmediate("B"));
                AtomicInteger turns = new AtomicInteger();
                OresFuture<Integer> result = scheduler.start(resume -> {
                    if (turns.getAndIncrement()==0) {
                        assertFalse(logs.tryAdmitImmediate("B"));
                        return OresScheduler.stdioAdmission(logs, "B");
                    }
                    assertNull(resume.failure());
                    return OresScheduler.done(42);
                });
                eventually(() -> logs.pendingAdmissionCount() == 1);
                assertFalse(logs.tryAdmitImmediate("C"));
                assertEquals(7, scheduler.startSync(() -> 7).get(2, TimeUnit.SECONDS));
                release.countDown();
                assertEquals(42, result.get(5, TimeUnit.SECONDS));
                logs.flushAsync().get(5, TimeUnit.SECONDS);
                assertEquals("AB", out.toString());
                assertEquals(2, turns.get());
            } finally { release.countDown(); }
        }
    }

    @Test void admissionOnlySinkFailureRemainsObservableWithoutDeliveryFuture() throws Exception {
        Writer sink = new Writer() {
            @Override public void write(char[] c, int offset, int count) throws IOException {
                throw new IOException("deliberate sink failure");
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(sink));
        assertTrue(logs.tryAdmitImmediate("A"));
        assertThrows(IllegalStateException.class, logs::close);
        assertThrows(IllegalStateException.class, () -> logs.tryAdmitImmediate("B"));
    }


    @Test void twoFullDescriptorsCannotCaptureTheOnlyGuestCarrier() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        final class GatedSink extends Writer {
            final StringBuilder text = new StringBuilder();
            @Override public void write(char[] c, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                text.append(c, off, len);
            }
            @Override public void flush() { }
            @Override public void close() { }
        }
        GatedSink out = new GatedSink(), err = new GatedSink();
        try (AsyncStdioLogs stdout = new AsyncStdioLogs(new PrintWriter(out));
             AsyncStdioLogs stderr = new AsyncStdioLogs(new PrintWriter(err));
             OresScheduler scheduler = new OresScheduler(1)) {
            try {
                String frame = "x".repeat(65_536);
                for (int i = 0; i < 64; i++) {
                    stdout.admitBuffered(frame).get(2, TimeUnit.SECONDS);
                    stderr.admitBuffered(frame).get(2, TimeUnit.SECONDS);
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                AtomicInteger outTurns = new AtomicInteger(), errTurns = new AtomicInteger();
                AtomicReference<Thread> carrier = new AtomicReference<>();
                OresFuture<Integer> first = scheduler.start(resume -> {
                    if (outTurns.getAndIncrement() == 0) {
                        carrier.set(Thread.currentThread());
                        return OresScheduler.stdioAdmission(stdout, "OUT\n");
                    }
                    assertNull(resume.failure());
                    return OresScheduler.done(41);
                });
                eventually(() -> stdout.pendingAdmissionCount() == 1);
                OresFuture<Integer> second = scheduler.start(resume -> {
                    if (errTurns.getAndIncrement() == 0) {
                        assertSame(carrier.get(), Thread.currentThread());
                        return OresScheduler.stdioAdmission(stderr, "ERR\n");
                    }
                    assertNull(resume.failure());
                    return OresScheduler.done(42);
                });
                eventually(() -> stderr.pendingAdmissionCount() == 1);
                assertEquals(7, scheduler.startSync(() -> {
                    assertSame(carrier.get(), Thread.currentThread());
                    return 7;
                }).get(2, TimeUnit.SECONDS));
                assertEquals(1, outTurns.get());
                assertEquals(1, errTurns.get());
                assertFalse(first.isDone());
                assertFalse(second.isDone());
                // Neither sink can make progress until the unrelated task runs.
                release.countDown();
                assertEquals(41, first.get(5, TimeUnit.SECONDS));
                assertEquals(42, second.get(5, TimeUnit.SECONDS));
                stdout.flushAsync().get(5, TimeUnit.SECONDS);
                stderr.flushAsync().get(5, TimeUnit.SECONDS);
                assertEquals(2, outTurns.get());
                assertEquals(2, errTurns.get());
                assertEquals(frame.repeat(64) + "OUT\n", out.text.toString());
                assertEquals(frame.repeat(64) + "ERR\n", err.text.toString());
            } finally {
                release.countDown();
            }
        }
    }

    @Test void blockedStdoutDoesNotDelayStderrOrUnrelatedWorkOnOneCarrier() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        StringBuilder stdout = new StringBuilder();
        StringWriter stderr = new StringWriter();
        Writer gated = new Writer() {
            @Override public void write(char[] c, int offset, int count) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt(); throw new IOException(failure);
                }
                stdout.append(c, offset, count);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs out = new AsyncStdioLogs(new PrintWriter(gated));
             AsyncStdioLogs err = new AsyncStdioLogs(new PrintWriter(stderr));
             OresScheduler scheduler = new OresScheduler(1)) {
            try {
                String frame = "x".repeat(65_536);
                for (int i = 0; i < 64; i++) out.admitBuffered(frame).get(2, TimeUnit.SECONDS);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                AtomicInteger evaluations = new AtomicInteger(), turns = new AtomicInteger();
                AtomicReference<ExecutionContext> owner = new AtomicReference<>();
                OresFuture<Integer> waiting = scheduler.start(resume -> {
                    if (turns.getAndIncrement() == 0) {
                        owner.set(OresScheduler.currentExecutionContext());
                        assertEquals(1, evaluations.incrementAndGet());
                        return OresScheduler.stdioAdmission(out, "KEEP");
                    }
                    assertSame(owner.get(), OresScheduler.currentExecutionContext());
                    assertNull(resume.failure());
                    assertEquals(1, evaluations.get());
                    return OresScheduler.done(42);
                });
                eventually(() -> out.pendingAdmissionCount() == 1);
                assertEquals(7, scheduler.startSync(() -> {
                    assertTrue(err.tryAdmitImmediate("diagnostic\n"));
                    return 7;
                }).get(2, TimeUnit.SECONDS));
                err.flushAsync().get(2, TimeUnit.SECONDS);
                assertEquals("diagnostic\n", stderr.toString());
                assertEquals(0, err.pendingAdmissionCount());
                assertFalse(waiting.isDone());
                assertEquals(1, turns.get());
                assertEquals(1, out.pendingAdmissionCount());
                release.countDown();
                assertEquals(42, waiting.get(5, TimeUnit.SECONDS));
                out.flushAsync().get(5, TimeUnit.SECONDS);
                assertEquals(frame.repeat(64) + "KEEP", stdout.toString());
                assertEquals(2, turns.get());
                assertEquals(1, evaluations.get());
                assertEquals(0, out.pendingAdmissionCount());
            } finally {
                release.countDown();
            }
        }
    }

    @Test void compilerAdmissionBoundaryUsesFastPathOrOwnedStepWithoutReevaluation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        StringBuilder output = new StringBuilder();
        Writer sink = new Writer() {
            @Override public void write(char[] c, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); throw new IOException(e);
                }
                output.append(c, off, len);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        StringWriter diagnostics = new StringWriter();
        try (AsyncStdioLogs out = new AsyncStdioLogs(new PrintWriter(sink));
             AsyncStdioLogs err = new AsyncStdioLogs(new PrintWriter(diagnostics));
             OresScheduler scheduler = new OresScheduler(1)) {
            try {
                assertThrows(IllegalStateException.class,
                        () -> OresScheduler.stdioAdmissionOrImmediate(err, "outside"));
                String frame = "x".repeat(65_536);
                for (int i = 0; i < 64; i++) out.admitBuffered(frame).get(2, TimeUnit.SECONDS);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                AtomicInteger turns = new AtomicInteger(), evaluated = new AtomicInteger();
                AtomicReference<ExecutionContext> owner = new AtomicReference<>();
                OresFuture<Integer> result = scheduler.start(resume -> {
                    if (turns.getAndIncrement() == 0) {
                        owner.set(OresScheduler.currentExecutionContext());
                        long dispatch = OresScheduler.currentDispatchId();
                        assertNull(OresScheduler.stdioAdmissionOrImmediate(err, "diagnostic\n"));
                        assertEquals(dispatch, OresScheduler.currentDispatchId());
                        assertEquals(1, evaluated.incrementAndGet());
                        OresScheduler.Step<Integer> step =
                                OresScheduler.stdioAdmissionOrImmediate(out, "KEEP");
                        assertNotNull(step);
                        return step;
                    }
                    assertSame(owner.get(), OresScheduler.currentExecutionContext());
                    assertNull(resume.failure());
                    assertEquals(1, evaluated.get());
                    return OresScheduler.done(42);
                });
                eventually(() -> out.pendingAdmissionCount() == 1);
                assertEquals(7, scheduler.startSync(() -> 7).get(2, TimeUnit.SECONDS));
                err.flushAsync().get(2, TimeUnit.SECONDS);
                assertEquals("diagnostic\n", diagnostics.toString());
                assertFalse(result.isDone());
                release.countDown();
                assertEquals(42, result.get(5, TimeUnit.SECONDS));
                assertNull(OresContext.sealBufferedOutput(null, out, err));
                assertNull(OresContext.closeBufferedOutput(null, out, err));
                assertEquals(frame.repeat(64) + "KEEP", output.toString());
                assertEquals(2, turns.get());
                assertEquals(1, evaluated.get());
            } finally { release.countDown(); }
        }
    }

    @Test void pairedOutputCleanupStillDrainsHealthyDescriptorAfterFailure() throws Exception {
        Writer failing = new Writer() {
            @Override public void write(char[] c, int off, int len) throws IOException {
                throw new IOException("intentional sink failure");
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        StringWriter diagnostics = new StringWriter();
        AsyncStdioLogs out = new AsyncStdioLogs(new PrintWriter(failing));
        AsyncStdioLogs err = new AsyncStdioLogs(new PrintWriter(diagnostics));
        assertTrue(out.tryAdmitImmediate("bad"));
        assertTrue(err.tryAdmitImmediate("diagnostic"));
        Throwable failure = OresContext.sealBufferedOutput(null, out, err);
        assertNotNull(OresContext.closeBufferedOutput(failure, out, err));
        assertEquals("diagnostic", diagnostics.toString());
        assertThrows(IllegalStateException.class, () -> err.tryAdmitImmediate("late"));
    }

    @Test void idlePeerFinalFlushStartsBeforeBlockedDescriptorJoin() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1), release = new CountDownLatch(1);
        CountDownLatch peerFlushed = new CountDownLatch(1);
        Writer stalled = new Writer() {
            @Override public void write(char[] c, int off, int len) { }
            @Override public void flush() throws IOException {
                blocked.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); throw new IOException(e);
                }
            }
            @Override public void close() { }
        };
        Writer idle = new Writer() {
            @Override public void write(char[] c, int off, int len) { }
            @Override public void flush() { peerFlushed.countDown(); }
            @Override public void close() { }
        };
        AsyncStdioLogs out = new AsyncStdioLogs(new PrintWriter(stalled));
        AsyncStdioLogs err = new AsyncStdioLogs(new PrintWriter(idle));
        var completion = new java.util.concurrent.CompletableFuture<Throwable>();
        Thread closer = Thread.ofPlatform().daemon(true).start(() -> {
            try {
                Throwable failure = OresContext.sealBufferedOutput(null, out, err);
                completion.complete(OresContext.closeBufferedOutput(failure, out, err));
            } catch (Throwable e) { completion.completeExceptionally(e); }
        });
        try {
            assertTrue(blocked.await(2, TimeUnit.SECONDS));
            assertTrue(peerFlushed.await(2, TimeUnit.SECONDS), "idle peer flush delayed by join");
            assertFalse(completion.isDone());
            assertThrows(IllegalStateException.class, () -> out.tryAdmitImmediate("late"));
            assertThrows(IllegalStateException.class, () -> err.tryAdmitImmediate("late"));
        } finally { release.countDown(); }
        assertNull(completion.get(5, TimeUnit.SECONDS));
        closer.join(2000);
        assertFalse(closer.isAlive());
    }
}
