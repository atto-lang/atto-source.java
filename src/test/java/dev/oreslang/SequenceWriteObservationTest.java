package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.OresContext;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Host-level storage frame checks on the actual evaluator's List branches. */
final class SequenceWriteObservationTest {
    private static final class ObservedList extends ArrayList<Object> {
        private int stores;
        ObservedList(List<Object> initial) { super(initial); }
        @Override public Object set(int index, Object value) {
            stores++;
            return super.set(index, value);
        }
    }
    private record Driver(Object evaluator, Method read, Method write, Ast.Expr receiver) {
        static Driver create() throws ReflectiveOperationException {
            Class<?> type = Class.forName("dev.oreslang.nodes.OresEvalRootNode$Evaluator");
            Class<?> env = Class.forName("dev.oreslang.nodes.OresEvalRootNode$Env");
            var ctor = type.getDeclaredConstructor(Ast.Program.class, OresContext.class,
                    String.class, long.class, boolean.class,
                    dev.oreslang.types.TypeChecker.BufferedStdioParkingProof.class,
                    dev.oreslang.compiler.AttoCoverageV1.class);
            ctor.setAccessible(true);
            var program = OresCompiler.parseAndTypeCheckNumericProfile("pub fnc main(): void { return; }", true);
            // No imports; these sequence branches do not use context or env.
            var evaluator = ctor.newInstance(program, null, "sequence-observation.atto", 0L, true, null, null);
            var read = type.getDeclaredMethod("indexValue", Object.class, Object.class,
                    env, Ast.Expr.class);
            var write = type.getDeclaredMethod("assignIndexValue", Object.class, Object.class,
                    Object.class, env, Ast.Expr.class);
            read.setAccessible(true);
            write.setAccessible(true);
            return new Driver(evaluator, read, write, new Ast.NameExpr("slots"));
        }
        Object invoke(Method method, Object... args) throws Throwable {
            try { return method.invoke(evaluator, args); }
            catch (InvocationTargetException e) { throw e.getCause(); }
        }
        Object get(ObservedList list, Object key) throws Throwable {
            return invoke(read, list, key, null, receiver);
        }
        Object set(ObservedList list, Object key, Object value) throws Throwable {
            return invoke(write, list, key, value, null, receiver);
        }
    }
    @Test
    void rejectedWritesNeverInvokeStorageMutation() throws Throwable {
        Driver d = Driver.create();
        for (int length : new int[]{0, 1, 2, 16}) {
            List<Object> before = new ArrayList<>();
            for (int i = 0; i < length; i++) before.add((long) i + 11);
            var list = new ObservedList(before);
            for (Object key : new Object[]{-1L, (long) length, Long.MIN_VALUE,
                    Long.MAX_VALUE, 2147483648L, 4294967296L, -4294967296L,
                    0.0, Double.NaN, "0", null}) {
                var writeFailure = assertThrows(IllegalArgumentException.class,
                        () -> d.set(list, key, 42L));
                var readFailure = assertThrows(IllegalArgumentException.class,
                        () -> d.get(list, key));
                assertEquals(readFailure.getMessage(), writeFailure.getMessage());
                assertEquals(before, list);
                assertEquals(0, list.stores);
            }
        }
        System.out.println("SEQUENCE_REJECTED_WRITE_FRAME_PASS cases=44");
    }
    @Test
    void admittedWritesMatchIndependentFrameOracle() throws Throwable {
        Driver d = Driver.create();
        Random random = new Random(0x25012500L);
        for (int i = 0; i < 4096; i++) {
            int length = 1 + random.nextInt(32);
            List<Object> before = new ArrayList<>();
            for (int j = 0; j < length; j++) before.add(random.nextLong());
            var list = new ObservedList(before);
            int at = random.nextInt(length);
            long value = random.nextLong();
            var expected = new ArrayList<>(before);
            expected.set(at, value);
            assertEquals(value, d.set(list, (long) at, value));
            assertEquals(expected, list);
            assertEquals(1, list.stores);
            assertEquals(value, d.get(list, (long) at));
        }
        System.out.println("SEQUENCE_ADMITTED_WRITE_FRAME_PASS cases=4096");
    }
}
