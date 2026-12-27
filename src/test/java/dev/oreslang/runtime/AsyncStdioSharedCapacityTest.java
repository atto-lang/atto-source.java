package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

// Host-only, fixed production quotas, not guest or zero-GC qualification.
final class AsyncStdioSharedCapacityTest {
    private static final int FRAME = 65_536;
    private static final int CAPACITY = 64 * FRAME;
    private static final String FULL = "x".repeat(FRAME);
    private static final String[] VECTORS = {"", "a", "é", "€", "😀", "a😀", "abcdefgh"};
    private static final int[] LENGTHS = {0, 1, 2, 3, 4, 5, 8};

    private static final class GatedWriter extends Writer {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final StringWriter output = new StringWriter();
        @Override public void write(char[] chars, int off, int len) throws IOException {
            entered.countDown();
            try {
                if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("sink timeout");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            output.write(chars, off, len);
        }
        @Override public void flush() {}
        @Override public void close() {}
    }

    private static int fill(AsyncStdioLogs host, GatedWriter sink, int remaining) throws Exception {
        assertTrue(host.tryAdmitImmediate(FULL));
        assertTrue(sink.entered.await(3, TimeUnit.SECONDS));
        for (int i = 1; i < 63; i++) assertTrue(host.tryAdmitImmediate(FULL));
        assertTrue(host.tryAdmitImmediate("x".repeat(FRAME - remaining)));
        return CAPACITY - remaining;
    }

    @Test void allUnicodeScalarsAndIsolatedSurrogates() {
        int valid = 0, invalid = 0;
        for (int cp = 0; cp <= 0x10ffff; cp++) {
            if (cp >= 0xd800 && cp <= 0xdfff) continue;
            String value = new String(Character.toChars(cp));
            assertEquals(value.getBytes(StandardCharsets.UTF_8).length, AsyncStdioLogs.checkedBytes(value));
            valid++;
        }
        for (int cp = 0xd800; cp <= 0xdfff; cp++) {
            String value = String.valueOf((char) cp);
            assertThrows(IllegalArgumentException.class, () -> AsyncStdioLogs.checkedBytes(value));
            invalid++;
        }
        assertEquals(1_112_064, valid);
        assertEquals(2_048, invalid);
    }

    @Test void sharedVectorsAtActualByteCapacity() throws Exception {
        int probes = 0;
        for (int remaining = 0; remaining <= 8; remaining++) {
            GatedWriter sink = new GatedWriter();
            try (AsyncStdioLogs host = new AsyncStdioLogs(new PrintWriter(sink))) {
                try {
                    int prefix = fill(host, sink, remaining);
                    long used = prefix;
                    StringBuilder suffix = new StringBuilder();
                    for (int i = 0; i < VECTORS.length; i++) {
                        String value = VECTORS[i];
                        int bytes = LENGTHS[i];
                        assertEquals(bytes, value.getBytes(StandardCharsets.UTF_8).length);
                        boolean expected = used + bytes <= CAPACITY;
                        assertEquals(expected, host.tryAdmitImmediate(value));
                        if (expected) {
                            used += bytes;
                            suffix.append(value);
                        }
                        probes++;
                    }
                    assertThrows(IllegalArgumentException.class, () -> host.tryAdmitImmediate("\ud800"));
                    assertThrows(IllegalArgumentException.class, () -> host.tryAdmitImmediate(FULL + "x"));
                    assertEquals(0, host.pendingAdmissionCount());
                    sink.release.countDown();
                    host.flushAsync().get(5, TimeUnit.SECONDS);
                    String actual = sink.output.toString();
                    assertEquals(prefix + suffix.length(), actual.length());
                    assertTrue(actual.startsWith("x".repeat(prefix)));
                    assertEquals(suffix.toString(), actual.substring(prefix));
                    assertEquals(used, actual.getBytes(StandardCharsets.UTF_8).length);
                } finally { sink.release.countDown(); }
            }
        }
        assertEquals(63, probes);
    }

    @Test void concurrentProducersConserveFinalEightBytes() throws Exception {
        GatedWriter sink = new GatedWriter();
        try (AsyncStdioLogs host = new AsyncStdioLogs(new PrintWriter(sink))) {
            try {
                int prefix = fill(host, sink, 8);
                CountDownLatch start = new CountDownLatch(1);
                try (var executor = Executors.newFixedThreadPool(16)) {
                    var results = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                    for (int i = 0; i < 16; i++) {
                        results.add(executor.submit(() -> {
                            if (!start.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                            return host.tryAdmitImmediate("é");
                        }));
                    }
                    start.countDown();
                    int accepted = 0;
                    for (var result : results) if (result.get(3, TimeUnit.SECONDS)) accepted++;
                    assertEquals(4, accepted);
                }
                assertFalse(host.tryAdmitImmediate("x"));
                assertEquals(0, host.pendingAdmissionCount());
                sink.release.countDown();
                host.flushAsync().get(5, TimeUnit.SECONDS);
                String actual = sink.output.toString();
                assertEquals(prefix + 4, actual.length());
                assertEquals("é".repeat(4), actual.substring(prefix));
                assertEquals(CAPACITY, actual.getBytes(StandardCharsets.UTF_8).length);
            } finally { sink.release.countDown(); }
        }
    }
}
