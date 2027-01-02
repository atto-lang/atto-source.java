package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class AsyncStdioLogsTest {
    @Test
    void utf8QuotaUsesExactScalarByteLengthWithoutReplacement() {
        for (String value : new String[]{"", "A", String.valueOf((char) 0), "\u007f", "\u0080", "\u07ff",
                "\u0800", "\uffff", "\ud800\udc00", "\udbff\udfff",
                "x".repeat(65_536), "\u00e9".repeat(32_768),
                "\u20ac".repeat(21_845) + "x", "\ud83d\ude00".repeat(16_384)}) {
            assertEquals(value.getBytes(StandardCharsets.UTF_8).length,
                    AsyncStdioLogs.checkedBytes(value));
        }
        for (String invalid : new String[]{"\ud800", "\udc00", "\ud800x", "x\ud800",
                "\udc00\ud800", "x".repeat(65_537), "\u00e9".repeat(32_769),
                "\u20ac".repeat(21_846), "\ud83d\ude00".repeat(16_385)}) {
            assertThrows(IllegalArgumentException.class, () -> AsyncStdioLogs.checkedBytes(invalid));
        }
        var random = new java.util.Random(1127L);
        for (int i = 0; i < 2048; i++) {
            var value = new StringBuilder();
            for (int j = 0; j < 32; j++) {
                int cp = random.nextInt(0x110000);
                if (cp < 0xd800 || cp > 0xdfff) value.appendCodePoint(cp);
            }
            String text = value.toString();
            assertEquals(text.getBytes(StandardCharsets.UTF_8).length, AsyncStdioLogs.checkedBytes(text));
        }
    }

    @Test
    void bufferedFramesAllowOneMiBAndLineFeedWithoutChangingLogLimits() throws Exception {
        var bytes = new ByteArrayOutputStream();
        String payload = "😀".repeat(262_144);
        try (var logs = AsyncStdioLogs.standardOutput(new PrintWriter(bytes, false, StandardCharsets.UTF_8))) {
            assertThrows(IllegalArgumentException.class, () -> logs.logAsync("x".repeat(65_537)));
            assertThrows(IllegalArgumentException.class, () -> logs.tryAdmitImmediate(payload + "!"));
            assertThrows(IllegalArgumentException.class, () -> logs.admitBuffered(payload + "!\n"));
            assertThrows(IllegalArgumentException.class, () -> logs.tryAdmitImmediate("\ud800\n"));
            assertTrue(logs.tryAdmitImmediate(payload));
            logs.admitBuffered(payload + "\n").get(2, TimeUnit.SECONDS);
            logs.logAsync("end").get(2, TimeUnit.SECONDS);
            assertEquals(payload + payload + "\nend", bytes.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void fullSizePendingFrameIsChargedAndCancellationReleasesItsBudget() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sink = new java.io.StringWriter() {
            @Override public void write(String text, int offset, int length) {
                started.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("sink timed out");
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                super.write(text, offset, length);
            }
        };
        String payload = "x".repeat(1_048_576);
        try (var logs = AsyncStdioLogs.standardOutput(new PrintWriter(sink))) {
            try {
                for (int i = 0; i < 4; i++) assertTrue(logs.tryAdmitImmediate(payload));
                assertTrue(started.await(2, TimeUnit.SECONDS));
                assertEquals(4 * 1_048_576, logs.retainedAcceptedBytes());
                assertFalse(logs.tryAdmitImmediate(payload + "\n"));
                var first = logs.admitBuffered(payload + "\n");
                assertFalse(first.isDone());
                assertThrows(ExecutionException.class, () -> logs.admitBuffered("!").get(1, TimeUnit.SECONDS));
                assertTrue(first.cancel(false));
                var next = logs.admitBuffered(payload + "\n");
                assertFalse(next.isDone());
                release.countDown();
                next.get(3, TimeUnit.SECONDS);
                logs.flushAsync().get(3, TimeUnit.SECONDS);
                assertEquals(payload.repeat(5) + "\n", sink.toString());
                assertEquals(0, logs.retainedAcceptedBytes());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void fifoFlushIsABarrierForAlreadyAcceptedRecords() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (AsyncStdioLogs logs = new AsyncStdioLogs(
                new PrintWriter(new OutputStreamWriter(bytes, StandardCharsets.UTF_8), true))) {
            logs.logAsync("one\n");
            logs.logAsync("two\n");
            logs.flushAsync().get(2, TimeUnit.SECONDS);
            assertEquals("one\ntwo\n", bytes.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void callerNeverWaitsForBlockedOutputSink() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        Writer slow = new Writer() {
            @Override public void write(char[] cbuf, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!unblock.await(3, TimeUnit.SECONDS)) throw new IOException("test sink timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(slow, true))) {
            logs.logAsync("first\n");
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try {
                var producer = java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> logs.logAsync("second\n"));
                producer.get(1, TimeUnit.SECONDS);
                assertFalse(logs.flushAsync().isDone());
            } finally {
                unblock.countDown();
            }
            logs.flushAsync().get(2, TimeUnit.SECONDS);
        } finally {
            unblock.countDown();
        }
    }

    @Test
    void overloadFailsFastAndRecordsCannotBeSilentlyDropped() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        Writer slow = new Writer() {
            @Override public void write(char[] c, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!unblock.await(5, TimeUnit.SECONDS)) throw new IOException("test sink timed out");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(slow, true))) {
            logs.logAsync("blocked\n");
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try {
                for (int i = 0; i < 1023; i++) logs.logAsync("queued\n");
                IllegalStateException error = assertThrows(IllegalStateException.class,
                        () -> logs.logAsync("over capacity\n"));
                assertTrue(error.getMessage().contains("queue is full"));
            } finally {
                unblock.countDown();
            }
            logs.flushAsync().get(3, TimeUnit.SECONDS);
        } finally {
            unblock.countDown();
        }
    }

    @Test
    void bufferedAdmissionWaitsInFifoWithoutBlockingCallerAndCancelsBeforeCommit() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        java.io.StringWriter backing = new java.io.StringWriter();
        Writer slow = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("sink timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
                backing.write(chars, off, len);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(slow))) {
            logs.admitBuffered("first|").get(1, TimeUnit.SECONDS);
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try {
                for (int i = 0; i < 1023; i++) {
                    assertTrue(logs.admitBuffered("q").isDone());
                }
                var first = logs.admitBuffered("A");
                var cancelled = logs.admitBuffered("DROP");
                var second = logs.admitBuffered("B");
                assertFalse(first.isDone());
                assertFalse(second.isDone());
                assertTrue(cancelled.cancel(false));
                assertThrows(IllegalStateException.class, () -> logs.logAsync("overtake"));
                release.countDown();
                first.get(3, TimeUnit.SECONDS);
                second.get(3, TimeUnit.SECONDS);
                assertFalse(first.cancel(false));
                logs.flushAsync().get(3, TimeUnit.SECONDS);
                assertEquals("first|" + "q".repeat(1023) + "AB", backing.toString());
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void zeroByteRecordsStillConsumeCountCapacityIncludingActiveSink() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Writer slow = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("sink timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(slow))) {
            try {
                logs.admitBuffered("first").get(1, TimeUnit.SECONDS);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (int i = 0; i < 1023; i++) logs.admitBuffered("").get(1, TimeUnit.SECONDS);
                var pending = logs.admitBuffered("");
                assertFalse(pending.isDone());
                assertEquals(1, logs.pendingAdmissionCount());
                assertTrue(pending.cancel(false));
                assertThrows(IllegalStateException.class, () -> logs.logAsync(""));
                release.countDown();
                logs.flushAsync().get(3, TimeUnit.SECONDS);
            } finally { release.countDown(); }
        }
    }

    @Test
    void bufferedAdmissionCountsInFlightBytesAndDoesNotOvertakeLargeWaiter() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicLong written = new java.util.concurrent.atomic.AtomicLong();
        Writer slow = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("sink timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
                written.addAndGet(len);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        String frame = "x".repeat(65_536);
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(slow))) {
            try {
                logs.admitBuffered(frame).get(1, TimeUnit.SECONDS);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (int i = 1; i < 64; i++) {
                    logs.admitBuffered(frame).get(1, TimeUnit.SECONDS);
                }
                var large = logs.admitBuffered(frame);
                var small = logs.admitBuffered("!");
                assertFalse(large.isDone());
                assertFalse(small.isDone());
                assertThrows(IllegalStateException.class, () -> logs.logAsync("overtake"));
                release.countDown();
                large.get(5, TimeUnit.SECONDS);
                small.get(5, TimeUnit.SECONDS);
                logs.flushAsync().get(5, TimeUnit.SECONDS);
                assertEquals(65L * 65_536 + 1, written.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void cancellationOfLargeHeadPromotesFittingSuccessorWhileSinkRemainsGated() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Writer slow = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("sink timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(slow))) {
            try {
                String frame = "x".repeat(65_536);
                for (int i = 0; i < 63; i++) logs.admitBuffered(frame).get(1, TimeUnit.SECONDS);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                logs.admitBuffered("x".repeat(65_535)).get(1, TimeUnit.SECONDS);
                var head = logs.admitBuffered("XX");
                var tail = logs.admitBuffered("Y");
                assertFalse(head.isDone());
                assertFalse(tail.isDone());
                assertTrue(head.cancel(false));
                tail.get(1, TimeUnit.SECONDS);
                assertFalse(tail.cancel(false));
                assertThrows(IllegalArgumentException.class,
                        () -> logs.admitBuffered(String.valueOf((char) 0xd800)));
                release.countDown();
                logs.flushAsync().get(3, TimeUnit.SECONDS);
            } finally { release.countDown(); }
        }
    }

    @Test
    void bufferedAdmissionQuotaAndSealSettleUnadmittedWaiters() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Writer slow = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("sink timeout");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(slow))) {
            logs.admitBuffered("first").get(1, TimeUnit.SECONDS);
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try {
                for (int i = 0; i < 1023; i++) assertTrue(logs.admitBuffered("q").isDone());
                var pending = new java.util.ArrayList<OresFuture<Void>>();
                for (int i = 0; i < 64; i++) pending.add(logs.admitBuffered("x"));
                assertThrows(ExecutionException.class,
                        () -> logs.admitBuffered("overflow").get(1, TimeUnit.SECONDS));
                assertTrue(pending.getFirst().cancel(false));
                var replacement = logs.admitBuffered("replacement");
                assertFalse(replacement.isDone());
                logs.sealAdmission();
                assertThrows(ExecutionException.class,
                        () -> replacement.get(1, TimeUnit.SECONDS));
                for (int i = 1; i < pending.size(); i++) {
                    final var waiter = pending.get(i);
                    assertThrows(ExecutionException.class, () -> waiter.get(1, TimeUnit.SECONDS));
                }
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void sinkFailuresPropagateIntoAwaitAndGracefulShutdown() throws Exception {
        Writer broken = new Writer() {
            @Override public void write(char[] cbuf, int off, int len) throws IOException {
                throw new IOException("sink-broken");
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(broken, true));
        OresFuture<Void> future = logs.logAsync("not-delivered\n");
        assertThrows(ExecutionException.class, () -> future.get(2, TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class, logs::close);
    }

    @Test
    void blockedSinkCannotAccumulateUnboundedFlushBarriers() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Writer blocked = new Writer() {
            @Override public void write(char[] chars, int off, int length) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("test sink timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(blocked, true))) {
            logs.logAsync("blocked\\n");
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            java.util.List<OresFuture<Void>> accepted = new java.util.ArrayList<>();
            try {
                for (int i = 0; i < 1024; i++) accepted.add(logs.flushAsync());
                IllegalStateException overflow = assertThrows(IllegalStateException.class,
                        logs::flushAsync);
                assertTrue(overflow.getMessage().contains("barriers exhausted"));
                assertFalse(accepted.get(0).isDone());
                assertFalse(accepted.get(accepted.size() - 1).isDone());
            } finally {
                release.countDown();
            }
            accepted.get(0).get(3, TimeUnit.SECONDS);
            accepted.get(accepted.size() - 1).get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @Test
    void lateFlushCannotOvertakeEarlierBarrierWhileRecordCompletionIsNotified() throws Exception {
        CountDownLatch sinkEntered = new CountDownLatch(1);
        CountDownLatch releaseSink = new CountDownLatch(1);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        Writer sink = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                sinkEntered.countDown();
                try {
                    if (!releaseSink.await(10, TimeUnit.SECONDS)) throw new IOException("sink timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(sink))) {
            OresFuture<Void> record = logs.logAsync("record\n");
            assertTrue(sinkEntered.await(2, TimeUnit.SECONDS));
            record.whenCompleteRuntime((value, failure) -> {
                callbackEntered.countDown();
                try {
                    if (!releaseCallback.await(10, TimeUnit.SECONDS))
                        throw new AssertionError("callback timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });
            java.util.List<Integer> observed =
                    java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            CountDownLatch callbacksDelivered = new CountDownLatch(2);
            OresFuture<Void> first = logs.flushAsync();
            first.whenCompleteRuntime((value, failure) -> {
                observed.add(1);
                callbacksDelivered.countDown();
            });
            try {
                releaseSink.countDown();
                assertTrue(callbackEntered.await(2, TimeUnit.SECONDS));
                OresFuture<Void> second = logs.flushAsync();
                second.whenCompleteRuntime((value, failure) -> {
                    observed.add(2);
                    callbacksDelivered.countDown();
                });
                assertFalse(first.isDone());
                assertFalse(second.isDone(), "late flush must wait for earlier callbacks");
                releaseCallback.countDown();
                first.get(3, TimeUnit.SECONDS);
                second.get(3, TimeUnit.SECONDS);
                assertTrue(callbacksDelivered.await(3, TimeUnit.SECONDS),
                        "both FIFO observer callbacks must run");
                assertEquals(java.util.List.of(1, 2), observed);
            } finally {
                releaseSink.countDown();
                releaseCallback.countDown();
            }
        } finally {
            releaseSink.countDown();
            releaseCallback.countDown();
        }
    }

    @Test
    void flushBarrierSubscribersReceiveFifoNotifications() throws Exception {
        CountDownLatch writerEntered = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        Writer slow = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                writerEntered.countDown();
                try {
                    if (!releaseWriter.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("test sink blocked too long");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(slow, true))) {
            logs.logAsync("one pending record\n");
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS));
            var notifications = java.util.Collections.synchronizedList(
                    new java.util.ArrayList<Integer>());
            var errors = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            try {
                for (int index = 0; index < 64; index++) {
                    final int registered = index;
                    logs.flushAsync().whenCompleteRuntime((unused, failure) -> {
                        if (failure != null) errors.compareAndSet(null, failure);
                        notifications.add(registered);
                    });
                }
            } finally {
                releaseWriter.countDown();
            }
            // The worker joins before assertions, so registration order is
            // observable without relying on sleep, polling or callback races.
            logs.close();
            assertNull(errors.get());
            assertEquals(java.util.stream.IntStream.range(0, 64).boxed().toList(),
                    notifications, "later flushes cannot notify before earlier flushes");
        } finally {
            releaseWriter.countDown();
        }
    }

    @Test
    void shutdownProducersMayEmitBeforeAdmissionSeals() throws Exception {
        // Models the admission window during physical actor retirement.
        // This is NOT an actual actor-generation/native-I/O retirement proof.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        AsyncStdioLogs logs = new AsyncStdioLogs(
                new PrintWriter(new OutputStreamWriter(bytes, StandardCharsets.UTF_8), true));
        CountDownLatch retiring = new CountDownLatch(1);
        CountDownLatch allowFinalLog = new CountDownLatch(1);
        var producer = java.util.concurrent.CompletableFuture.runAsync(() -> {
            retiring.countDown();
            try {
                if (!allowFinalLog.await(2, TimeUnit.SECONDS)) {
                    throw new AssertionError("producer was not released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            logs.logAsync("actor-retirement\n");
        });
        try {
            logs.logAsync("normal-turn\n");
            assertTrue(retiring.await(2, TimeUnit.SECONDS));
            allowFinalLog.countDown();
            producer.get(2, TimeUnit.SECONDS);
            logs.sealAdmission();
            assertThrows(IllegalStateException.class, () -> logs.logAsync("too-late\n"));
            logs.close();
            assertEquals("normal-turn\nactor-retirement\n",
                    bytes.toString(StandardCharsets.UTF_8));
        } finally {
            allowFinalLog.countDown();
        }
    }

    @Test
    void sealingAdmissionNeverWaitsOnStuckStdoutWriter() throws Exception {
        CountDownLatch enteredWrite = new CountDownLatch(1);
        CountDownLatch releaseSink = new CountDownLatch(1);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Writer blocked = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                enteredWrite.countDown();
                try {
                    if (!releaseSink.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("sink deadline");
                    }
                    bytes.write(new String(chars, off, len).getBytes(StandardCharsets.UTF_8));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(blocked, true));
        try {
            OresFuture<Void> accepted = logs.logAsync("accepted-before-seal\n");
            assertTrue(enteredWrite.await(2, TimeUnit.SECONDS));
            java.util.concurrent.CompletableFuture.runAsync(logs::sealAdmission)
                    .get(1, TimeUnit.SECONDS);
            assertThrows(IllegalStateException.class, () -> logs.logAsync("rejected-after-seal\n"));
            assertFalse(accepted.cancel(false), "accepted output cannot be retracted");
            releaseSink.countDown();
            logs.close();
            assertEquals("accepted-before-seal\n", bytes.toString(StandardCharsets.UTF_8));
        } finally {
            releaseSink.countDown();
        }
    }

    @Test
    void timedOutDrainMustNotReenterBlockedWriterForFinalFlush() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Writer blocked = new Writer() {
            @Override public void write(char[] chars, int off, int length) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("test sink timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(blocked, true));
        try {
            var inFlight = logs.logAsync("blocked\n");
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            var queued = logs.logAsync("queued");
            var barrier = logs.flushAsync();
            assertEquals(14, logs.retainedAcceptedBytes());
            assertEquals(2, logs.retainedAcceptedRecords());
            // A worker owns the sink lock. close() must report incomplete
            // shutdown within its deadline without entering that monitor.
            IllegalStateException timeout = assertThrows(IllegalStateException.class, logs::close);
            assertTrue(timeout.getMessage().contains("shutdown deadline"));
            for (var receipt : java.util.List.of(inFlight, queued, barrier)) {
                var error = assertThrows(ExecutionException.class,
                        () -> receipt.get(1, TimeUnit.SECONDS));
                assertSame(timeout, error.getCause());
            }
            assertEquals(8, logs.retainedAcceptedBytes());
            assertEquals(1, logs.retainedAcceptedRecords());
            release.countDown();
            assertThrows(IllegalStateException.class, logs::close);
            assertEquals(0, logs.retainedAcceptedBytes());
            assertEquals(0, logs.retainedAcceptedRecords());
            assertThrows(ExecutionException.class, () -> inFlight.get(1, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
    }

    @Test
    void synchronousOnlyOutputStillGetsFinalFlushFromDrainWorker() {
        java.io.StringWriter backing = new java.io.StringWriter();
        java.util.concurrent.atomic.AtomicReference<String> flushed = new java.util.concurrent.atomic.AtomicReference<>();
        Writer buffered = new Writer() {
            @Override public void write(char[] chars, int off, int len) {
                backing.write(chars, off, len);
            }
            @Override public void flush() {
                flushed.set(backing.toString());
            }
            @Override public void close() { }
        };
        PrintWriter output = new PrintWriter(buffered, false);
        AsyncStdioLogs logs = new AsyncStdioLogs(output);
        // No async records were ever submitted; the old implementation
        // skipped the worker and OresContext.close() synchronously flushed.
        output.print("sync-only");
        assertNull(flushed.get());
        logs.close();
        assertEquals("sync-only", flushed.get());
    }

    @Test
    void blockedSynchronousOnlyFinalFlushIsBounded() {
        CountDownLatch enteredFlush = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Writer blocked = new Writer() {
            @Override public void write(char[] chars, int off, int len) { }
            @Override public void flush() throws IOException {
                enteredFlush.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) {
                        throw new IOException("test sink flush timeout");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            @Override public void close() { }
        };
        AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(blocked, false));
        try {
            IllegalStateException deadline = assertThrows(IllegalStateException.class, logs::close);
            assertTrue(enteredFlush.getCount() == 0L, "final flush must reach the worker");
            assertTrue(deadline.getMessage().contains("shutdown deadline"));
        } finally {
            release.countDown();
        }
    }

    @Test
    void sealedWriterRejectsNewFlushBarrierEvenWhenNoRecordsArePending() throws Exception {
        AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(new java.io.StringWriter()));
        logs.sealAdmission();
        OresFuture<Void> late = logs.flushAsync();
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> late.get(2, TimeUnit.SECONDS));
        assertTrue(failure.getCause().getMessage().contains("closed"));
        assertThrows(IllegalStateException.class, () -> logs.logAsync("late\n"));
        logs.close();
    }

    @Test
    @org.junit.jupiter.api.Timeout(45)
    void cancellationRacingWithAdmissionHasExactlyOneObservableOutcome() throws Exception {
        // Race cancellation against the drain's capacity release. Either
        // cancellation wins before enqueue or admission wins and writes once.
        // The second waiter must survive in FIFO order in both cases.
        for (int trial = 0; trial < 8; trial++) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var race = new CountDownLatch(1);
            var backing = new java.io.StringWriter();
            Writer gated = new Writer() {
                @Override public void write(char[] chars, int off, int len) throws IOException {
                    entered.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                    backing.write(chars, off, len);
                }
                @Override public void flush() { }
                @Override public void close() { }
            };
            try (var logs = new AsyncStdioLogs(new PrintWriter(gated))) {
                try {
                    logs.admitBuffered("S").get(2, TimeUnit.SECONDS);
                    assertTrue(entered.await(2, TimeUnit.SECONDS));
                    for (int i = 0; i < 1023; i++) logs.admitBuffered("q").get(2, TimeUnit.SECONDS);
                    var candidate = logs.admitBuffered("A");
                    var follower = logs.admitBuffered("B");
                    assertEquals(2, logs.pendingAdmissionCount());
                    var cancel = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            if (!race.await(5, TimeUnit.SECONDS)) throw new AssertionError("race timeout");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                        return candidate.cancel(false);
                    });
                    race.countDown();
                    release.countDown();
                    boolean cancelled = cancel.get(5, TimeUnit.SECONDS);
                    if (!cancelled) candidate.get(5, TimeUnit.SECONDS);
                    else assertTrue(candidate.isCancelled());
                    follower.get(5, TimeUnit.SECONDS);
                    logs.flushAsync().get(5, TimeUnit.SECONDS);
                    assertEquals(0, logs.pendingAdmissionCount());
                    assertFalse(candidate.cancel(false));
                    assertEquals("S" + "q".repeat(1023) + (cancelled ? "B" : "AB"), backing.toString());
                } finally {
                    race.countDown();
                    release.countDown();
                }
            }
        }
    }


    // Reconciled from historical #1344 against current receipt-returning API.
    @Test
    void failedWriterCannotPoisonIndependentHealthyWriter() throws Exception {
        Writer failed = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                throw new IOException("isolated sink failure");
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        var healthyBytes = new ByteArrayOutputStream();
        var bad = new AsyncStdioLogs(new PrintWriter(failed, true));
        try (var healthy = new AsyncStdioLogs(new PrintWriter(
                new OutputStreamWriter(healthyBytes, StandardCharsets.UTF_8), true))) {
            try {
                var rejected = bad.logAsync("bad\n");
                var original = assertThrows(ExecutionException.class,
                        () -> rejected.get(2, TimeUnit.SECONDS)).getCause();
                assertNotNull(original);
                var lateBarrier = bad.flushAsync();
                assertSame(original, assertThrows(ExecutionException.class,
                        () -> lateBarrier.get(2, TimeUnit.SECONDS)).getCause());
                assertSame(original, assertThrows(IllegalStateException.class,
                        () -> bad.logAsync("late\n")).getCause());
                healthy.logAsync("healthy\n").get(2, TimeUnit.SECONDS);
                assertEquals("healthy\n", healthyBytes.toString(StandardCharsets.UTF_8));
            } finally {
                assertThrows(IllegalStateException.class, bad::close);
            }
            healthy.logAsync("still-healthy\n").get(2, TimeUnit.SECONDS);
            assertEquals("healthy\nstill-healthy\n", healthyBytes.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void synchronousOnlyFinalFlushFailureIsReportedAndSticky() throws Exception {
        Writer sink = new Writer() {
            @Override public void write(char[] chars, int off, int len) { }
            @Override public void flush() throws IOException {
                throw new IOException("final flush failed");
            }
            @Override public void close() { }
        };
        var output = new PrintWriter(sink, false);
        var logs = new AsyncStdioLogs(output);
        output.print("sync-only");
        var first = assertThrows(IllegalStateException.class, logs::close);
        assertNotNull(first.getCause());
        assertTrue(first.getCause().getMessage().contains("final flush error"));
        var second = assertThrows(IllegalStateException.class, logs::close);
        assertSame(first.getCause(), second.getCause());
        var rejected = logs.flushAsync();
        assertSame(first.getCause(), assertThrows(ExecutionException.class,
                () -> rejected.get(2, TimeUnit.SECONDS)).getCause());
    }

    @Test
    void admittedBarrierSurvivesSealWhileLateBarrierFails() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var backing = new java.io.StringWriter();
        Writer gated = new Writer() {
            @Override public void write(char[] chars, int off, int len) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                backing.write(chars, off, len);
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        try (var logs = new AsyncStdioLogs(new PrintWriter(gated))) {
            try {
                var record = logs.logAsync("accepted\n");
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                var barrier = logs.flushAsync();
                java.util.concurrent.CompletableFuture.runAsync(logs::sealAdmission)
                        .get(2, TimeUnit.SECONDS);
                var late = logs.flushAsync();
                assertTrue(assertThrows(ExecutionException.class,
                        () -> late.get(2, TimeUnit.SECONDS)).getCause().getMessage().contains("closed"));
                assertThrows(IllegalStateException.class, () -> logs.logAsync("late\n"));
                assertFalse(record.isDone());
                assertFalse(barrier.isDone());
                release.countDown();
                record.get(2, TimeUnit.SECONDS);
                barrier.get(2, TimeUnit.SECONDS);
                assertEquals("accepted\n", backing.toString());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void zeroByteActiveRecordKeepsPhysicalItemChargeAfterLogicalDeadline() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        Writer blocked = new Writer() {
            @Override public void write(char[] chars, int off, int length) { }
            @Override public void flush() throws IOException {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); throw new IOException(e);
                }
            }
            @Override public void close() { }
        };
        AsyncStdioLogs logs = new AsyncStdioLogs(new PrintWriter(blocked));
        try {
            var active = logs.logAsync("");
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            var queued = logs.logAsync("é");
            assertEquals(2, logs.retainedAcceptedBytes());
            assertEquals(2, logs.retainedAcceptedRecords());
            logs.beginClose();
            var timeout = assertThrows(IllegalStateException.class,
                    () -> logs.awaitCloseUntil(System.nanoTime() - 1));
            assertTrue(timeout.getMessage().contains("shutdown deadline"));
            assertSame(timeout, assertThrows(ExecutionException.class,
                    () -> active.get(1, TimeUnit.SECONDS)).getCause());
            assertSame(timeout, assertThrows(ExecutionException.class,
                    () -> queued.get(1, TimeUnit.SECONDS)).getCause());
            assertEquals(0, logs.retainedAcceptedBytes());
            assertEquals(1, logs.retainedAcceptedRecords());
            release.countDown();
            assertThrows(IllegalStateException.class, logs::close);
            assertEquals(0, logs.retainedAcceptedBytes());
            assertEquals(0, logs.retainedAcceptedRecords());
        } finally { release.countDown(); }
    }

    @Test
    void threeOutputLanesRetainPhysicalChargeAndDrainPeersIndependently() throws Exception {
        for (int blockedLane = 0; blockedLane < 3; blockedLane++) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            Writer stalled = new Writer() {
                @Override public void write(char[] chars, int off, int length) throws IOException {
                    entered.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("gate timeout");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt(); throw new IOException(e);
                    }
                }
                @Override public void flush() { }
                @Override public void close() { }
            };
            var captured = new java.io.StringWriter[]{new java.io.StringWriter(), new java.io.StringWriter(), new java.io.StringWriter()};
            var lanes = new AsyncStdioLogs[3];
            for (int i = 0; i < 3; i++) lanes[i] = new AsyncStdioLogs(new PrintWriter(i == blockedLane ? stalled : captured[i]));
            var blocked = lanes[blockedLane];
            try {
                var active = blocked.logAsync("😀");
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (int i = 0; i < 3; i++) if (i != blockedLane) {
                    lanes[i].logAsync("peer" + i).get(2, TimeUnit.SECONDS);
                    lanes[i].flushAsync().get(2, TimeUnit.SECONDS);
                    assertEquals("peer" + i, captured[i].toString());
                }
                assertEquals(4, blocked.retainedAcceptedBytes());
                assertEquals(1, blocked.retainedAcceptedRecords());
                blocked.beginClose();
                var failure = assertThrows(IllegalStateException.class,
                        () -> blocked.awaitCloseUntil(System.nanoTime() - 1));
                assertSame(failure, assertThrows(ExecutionException.class,
                        () -> active.get(1, TimeUnit.SECONDS)).getCause());
                assertEquals(4, blocked.retainedAcceptedBytes());
                assertEquals(1, blocked.retainedAcceptedRecords());
                release.countDown();
                assertThrows(IllegalStateException.class, blocked::close);
                assertEquals(0, blocked.retainedAcceptedBytes());
                assertEquals(0, blocked.retainedAcceptedRecords());
                for (int i = 0; i < 3; i++) if (i != blockedLane) {
                    lanes[i].logAsync("after").get(2, TimeUnit.SECONDS);
                    lanes[i].flushAsync().get(2, TimeUnit.SECONDS);
                    assertEquals("peer" + i + "after", captured[i].toString());
                }
            } finally {
                release.countDown();
                for (int i = 0; i < 3; i++) {
                    if (i == blockedLane) {
                        try { lanes[i].close(); } catch (IllegalStateException expected) { }
                    } else lanes[i].close();
                }
            }
        }
    }
}
