package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.OresContext;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Host-level refinement of the actual evaluator's list-backed assignment path.
 * No guest authority, concurrency, native AOT or expression-evaluation claim. */
final class SequenceWriteFrameTest {
    private static final class Fixture {
        final Object evaluator;
        final Method assign;

        Fixture() throws ReflectiveOperationException {
            Class<?> type = Class.forName("dev.oreslang.nodes.OresEvalRootNode$Evaluator");
            var constructor = type.getDeclaredConstructor(Ast.Program.class, OresContext.class,
                    String.class, long.class, boolean.class,
                    dev.oreslang.types.TypeChecker.BufferedStdioParkingProof.class,
                    dev.oreslang.compiler.AttoCoverageV1.class);
            constructor.setAccessible(true);
            // Import-free checked program. The list branch needs neither context nor Env.
            evaluator = constructor.newInstance(OresCompiler.parseAndTypeCheckNumericProfile(
                    "pub fnc main(): void { return; }", true), null, "sequence-frame.atto", 0L, true, null, null);
            var methods = Arrays.stream(type.getDeclaredMethods())
                    .filter(m -> m.getName().equals("assignIndexValue") && m.getParameterCount() == 5)
                    .toList();
            assertEquals(1, methods.size(), "actual assignment path must be unambiguous");
            assign = methods.getFirst();
            assign.setAccessible(true);
        }

        Object write(List<Object> storage, Object index, Object value) throws Throwable {
            try {
                return assign.invoke(evaluator, storage, index, value, null, null);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> storage(String kind, int length) throws ReflectiveOperationException {
        List<Object> result;
        if (kind.equals("plain")) {
            result = new ArrayList<>();
        } else {
            var type = Class.forName("dev.oreslang.nodes.OresEvalRootNode$NativeAttoSequence");
            var constructor = type.getDeclaredConstructor(String.class);
            constructor.setAccessible(true);
            result = (List<Object>) constructor.newInstance(kind);
        }
        for (int i = 0; i < length; i++) result.add((long) i * 17 + 3);
        return result;
    }

    private static final List<String> KINDS = List.of("plain", "Array", "List", "Vector");
    private static final int[] LENGTHS = {0, 1, 2, 7, 32};
    private static final long[] BOUNDARIES = {Long.MIN_VALUE, -4294967296L,
            Integer.MIN_VALUE - 1L, Integer.MIN_VALUE, -1L, 0L, 1L, 2L,
            Integer.MAX_VALUE - 1L, Integer.MAX_VALUE, Integer.MAX_VALUE + 1L,
            4294967296L, Long.MAX_VALUE};

    private static void compare(Fixture fixture, String kind, int length, long raw) throws Throwable {
        List<Object> actual = storage(kind, length);
        List<Object> expected = new ArrayList<>(actual);
        Long replacement = -1234567L;
        BigInteger wide = BigInteger.valueOf(raw);
        boolean inBounds = wide.signum() >= 0 && wide.compareTo(BigInteger.valueOf(length)) < 0;
        if (inBounds) {
            expected.set(wide.intValueExact(), replacement);
            assertSame(replacement, fixture.write(actual, raw, replacement));
        } else {
            RuntimeException failure = assertThrows(RuntimeException.class,
                    () -> fixture.write(actual, raw, replacement));
            assertInstanceOf(dev.oreslang.runtime.UntrappableTaskFailure.class, failure);
            boolean representable = wide.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) >= 0
                    && wide.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) <= 0;
            String diagnostic = representable ? "array/list/tuple index " + raw + " outside length " + length
                    : "array/list index outside supported signed 32-bit range";
            assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
        }
        assertEquals(expected, actual, () -> kind + " length=" + length + " index=" + raw);
    }

    @Test
    void actualAssignmentPreservesFrameAndRejectedState() throws Throwable {
        Fixture fixture = new Fixture();
        int cases = 0;
        for (String kind : KINDS) {
            for (int length : LENGTHS) {
                for (long raw : BOUNDARIES) {
                    compare(fixture, kind, length, raw);
                    cases++;
                }
                for (long raw = -1; raw <= length; raw++) {
                    compare(fixture, kind, length, raw);
                    cases++;
                }
            }
        }
        assertEquals(468, cases);
        System.out.println("SEQUENCE_WRITE_FRAME_PASS cases=" + cases);
    }

    @Test
    void invalidHostIndexTypesPreserveStateAndPermitSubsequentValidWrite() throws Throwable {
        Fixture fixture = new Fixture();
        for (String kind : KINDS) {
            for (Object invalid : new Object[]{null, "1", true, 1.0f, 1.0d,
                    Double.NaN, BigInteger.ONE}) {
                List<Object> actual = storage(kind, 2);
                List<Object> before = new ArrayList<>(actual);
                IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> fixture.write(actual, invalid, 99L));
                assertTrue(failure.getMessage().contains("array/list index must be an integer"),
                        failure::getMessage);
                assertEquals(before, actual);
                assertEquals(99L, fixture.write(actual, 1L, 99L));
                assertEquals(List.of(3L, 99L), actual);
            }
        }
        System.out.println("SEQUENCE_WRITE_HOST_TYPE_CONTROLS_PASS cases=28");
    }

    @Test
    void actualSequentialHistoriesRefineIndependentWideModel() throws Throwable {
        Fixture fixture = new Fixture();
        int histories = 0, transitions = 0, rejected = 0, accepted = 0, identityChecks = 0;
        for (String kind : KINDS) {
            for (int length = 0; length <= 3; length++) {
                // Exhaust all ordered histories of four operations from seven choices.
                // The independent model uses wide integer bounds, never narrowing a
                // rejected input. Two distinct writes to slot zero expose ordering.
                long[] indices = {0L, 0L, 1L, -1L, length, 4294967296L, -4294967296L};
                long[] values = {101L, 102L, 201L, 301L, 401L, 501L, 601L};
                for (int history = 0; history < 2401; history++) {
                    List<Object> actual = storage(kind, length);
                    List<Object> expected = new ArrayList<>(actual);
                    int code = history;
                    for (int step = 0; step < 4; step++) {
                        int operation = code % 7;
                        code /= 7;
                        long index = indices[operation];
                        Long value = values[operation];
                        BigInteger wide = BigInteger.valueOf(index);
                        if (wide.signum() >= 0 && wide.compareTo(BigInteger.valueOf(length)) < 0) {
                            expected.set(wide.intValueExact(), value);
                            assertSame(value, fixture.write(actual, index, value));
                            accepted++;
                        } else {
                            RuntimeException failure = assertThrows(RuntimeException.class,
                                    () -> fixture.write(actual, index, value));
                            assertInstanceOf(dev.oreslang.runtime.UntrappableTaskFailure.class, failure);
                            boolean representable = wide.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) >= 0
                                    && wide.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) <= 0;
                            String diagnostic = representable ? "array/list/tuple index " + index + " outside length " + length
                                    : "array/list index outside supported signed 32-bit range";
                            assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
                            rejected++;
                        }
                        assertEquals(expected, actual, kind + " length=" + length + " history=" + history + " step=" + step);
                        for (int slot = 0; slot < length; slot++) {
                            assertSame(expected.get(slot), actual.get(slot),
                                    "the scalar storage path must retain exact slot objects");
                            identityChecks++;
                        }
                        transitions++;
                    }
                    histories++;
                }
            }
        }
        assertEquals(38416, histories);
        assertEquals(153664, transitions);
        assertEquals(43904, accepted);
        assertEquals(109760, rejected);
        assertEquals(230496, identityChecks);
        System.out.println("SEQUENCE_WRITE_HISTORY_PASS histories=" + histories
                + " transitions=" + transitions + " accepted=" + accepted + " rejected=" + rejected
                + " identityChecks=" + identityChecks);
    }
}
