package dev.oreslang;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Host-level differential of the actual evaluator helper, not guest/AOT evidence. */
final class SequenceIndexRefinementTest {
    private static final Method CHECKED = findHelper();

    private static Method findHelper() {
        try {
            Class<?> evaluator = Class.forName(
                    "dev.oreslang.nodes.OresEvalRootNode$Evaluator");
            Method m = evaluator.getDeclaredMethod("checkedSequenceIndex", Object.class, int.class);
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("actual evaluator index helper unavailable", e);
        }
    }

    private static int actual(Object value, int length) throws Throwable {
        try {
            return (Integer) CHECKED.invoke(null, value, length);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static void check(long raw, int length) throws Throwable {
        BigInteger wide = BigInteger.valueOf(raw);
        boolean accepted = wide.signum() >= 0
                && wide.compareTo(BigInteger.valueOf(length)) < 0;
        if (accepted) {
            assertEquals(wide.intValueExact(), actual(raw, length));
        } else {
            assertThrows(IllegalArgumentException.class, () -> actual(raw, length));
        }
    }

    @Test
    void signedBoundaryAndDeterministicWideDomain() throws Throwable {
        int[] lengths = {0, 1, 2, 127, 128, 65536, Integer.MAX_VALUE};
        long[] values = {Long.MIN_VALUE, -4294967296L, Integer.MIN_VALUE - 1L,
                Integer.MIN_VALUE, -1L, 0L, 1L, 2L, 126L, 127L, 128L,
                65535L, 65536L, Integer.MAX_VALUE - 1L, Integer.MAX_VALUE,
                Integer.MAX_VALUE + 1L, 4294967296L, Long.MAX_VALUE};
        for (int length : lengths) {
            for (long raw : values) check(raw, length);
        }
        Random random = new Random(0x24932496L);
        for (int k = 0; k < 4096; k++) {
            int length = random.nextInt(Integer.MAX_VALUE);
            check(random.nextLong(), length);
            check(random.nextInt(Integer.MAX_VALUE), length);
            check((long) length - 1, length);
            check(length, length);
        }
        System.out.println("SEQUENCE_INDEX_DIFFERENTIAL_PASS cases=16510");
    }

    @Test
    void allSupportedIntegralHostRepresentationsPreserveIndex() throws Throwable {
        for (Object value : new Object[]{(byte) 1, (short) 1, 1, 1L}) {
            assertEquals(1, actual(value, 2));
            assertThrows(IllegalArgumentException.class, () -> actual(value, 1));
        }
    }

    @Test
    void nonIntegralHostRepresentationsRejectEvenWhenNumericallyInRange() {
        for (Object value : new Object[]{null, "1", true, 1.0f, 1.0d,
                1.5d, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                BigInteger.ONE, BigDecimal.ONE, new java.util.concurrent.atomic.AtomicInteger(1)}) {
            IllegalArgumentException failure = assertThrows(
                    IllegalArgumentException.class, () -> actual(value, 2));
            assertTrue(failure.getMessage().contains("array/list index must be an integer"),
                    failure::getMessage);
        }
    }
}
