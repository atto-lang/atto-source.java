package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class IncrementalCompilerObservationTest {
    private static final String ID = "src/main.atto";
    private static Map<String,String> source(boolean value) {
        return Map.of(ID, "pub fnc main(): bool { return " + value + "; }");
    }
    @Test
    void detachedProfilesAndRollback() {
        var c = new IncrementalCompiler();
        var initial = c.observeCache();
        assertEquals(0, initial.revision());
        assertTrue(initial.legacy().isEmpty() && initial.strict().isEmpty());
        var legacy = c.compile(source(true));
        var one = c.observeCache();
        assertEquals(1, one.revision());
        assertEquals(legacy.units().get(ID).sourceDigest(), one.legacy().get(ID).sourceDigest());
        assertTrue(one.strict().isEmpty());
        var strict = c.compileStrictAtto(source(false));
        var two = c.observeCache();
        assertEquals(2, two.revision());
        assertEquals(one.legacy(), two.legacy());
        assertEquals(strict.units().get(ID).abiDigest(), two.strict().get(ID).abiDigest());
        assertNotEquals(two.legacy().get(ID).sourceDigest(), two.strict().get(ID).sourceDigest());
        assertThrows(UnsupportedOperationException.class, () -> two.strict().clear());
        assertThrows(UnsupportedOperationException.class, () -> two.legacy().get(ID).dependencies().add("bogus"));
        assertThrows(IllegalArgumentException.class, () -> c.compileStrictAtto(
                Map.of(ID, "pub fnc main(): bool { return 9007199254740993 eq 7.0; }")));
        assertSame(two, c.observeCache());
        c.compileStrictAtto(Map.of());
        var three = c.observeCache();
        assertEquals(3, three.revision());
        assertEquals(one.legacy(), three.legacy());
        assertTrue(three.strict().isEmpty());
        assertEquals(strict.units().get(ID).sourceDigest(), two.strict().get(ID).sourceDigest());
        c.clear();
        var four = c.observeCache();
        assertEquals(4, four.revision());
        assertTrue(four.legacy().isEmpty() && four.strict().isEmpty());
        assertFalse(one.legacy().isEmpty());
    }

    @Test
    void readerDoesNotAcquireCompilerMonitor() throws Exception {
        var c = new IncrementalCompiler();
        c.compile(source(true));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var writer = pool.submit(() -> {
                synchronized(c) {
                    entered.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                }
                return null;
            });
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                var reader = pool.submit(c::observeCache);
                assertEquals(1, reader.get(5, TimeUnit.SECONDS).revision());
            } finally { release.countDown(); }
            writer.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void concurrentObservationsSeeOnlyCompletePublishedTransactions() throws Exception {
        var c = new IncrementalCompiler();
        var known = new IncrementalCompiler();
        String a = known.compile(source(true)).units().get(ID).sourceDigest();
        String b = known.compileStrictAtto(source(false)).units().get(ID).sourceDigest();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(1);
            var writer = pool.submit(() -> {
                try {
                    start.await();
                    for (int i=0;i<20;i++) {
                        c.compile(source(true));
                        c.compileStrictAtto(source(false));
                        c.clear();
                    }
                } finally { done.countDown(); }
                return null;
            });
            var reader = pool.submit(() -> {
                long last=0;
                start.countDown();
                do {
                    var s=c.observeCache();
                    assertTrue(s.revision()>=last);
                    last=s.revision();
                    switch ((int)(last%3)) {
                        case 0 -> assertTrue(s.legacy().isEmpty()&&s.strict().isEmpty());
                        case 1 -> {
                            assertEquals(a,s.legacy().get(ID).sourceDigest());
                            assertTrue(s.strict().isEmpty());
                        }
                        case 2 -> {
                            assertEquals(a,s.legacy().get(ID).sourceDigest());
                            assertEquals(b,s.strict().get(ID).sourceDigest());
                        }
                        default -> throw new AssertionError();
                    }
                    Thread.yield();
                } while (done.getCount()!=0);
                return null;
            });
            writer.get(60,TimeUnit.SECONDS);
            reader.get(10,TimeUnit.SECONDS);
            assertEquals(60,c.observeCache().revision());
        }
    }
}
