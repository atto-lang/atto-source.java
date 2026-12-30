import java.util.Arrays;
import java.util.Random;
import java.util.function.Consumer;

public final class Rir2Test {
    private static void reject(Consumer<long[]> fn, long[] state) {
        long[] before = state == null ? null : state.clone();
        try {
            fn.accept(state);
            throw new AssertionError("accepted invalid state");
        } catch (IllegalArgumentException expected) {
            if (!Arrays.equals(before, state)) throw new AssertionError("partial write");
        }
    }

    static void run(int width, int count, Consumer<long[]> forward, Consumer<long[]> inverse) {
        int end = count - 1;
        long mask = -1L >>> (64 - width);
        Random random = new Random(width * 100L + count);
        for (int k = 0; k < 128; k++) {
            long[] input = new long[count];
            for (int i = 0; i < count; i++)
                input[i] = switch (k) {
                    case 0 -> 0;
                    case 1 -> mask;
                    case 2 -> i == 0 ? mask : 1;
                    case 3 -> 1L << (width - 1);
                    default -> random.nextLong() & mask;
                };
            long[] state = input.clone(), expected = input.clone();
            // [a,b] -> [a+b,b] -> [a+b,-a] -> [(a+b)^(-a),-a] -> swap
            expected[0] = -input[0] & mask;
            expected[end] = ((input[0] + input[end]) ^ expected[0]) & mask;
            forward.accept(state);
            if (!Arrays.equals(expected, state)) throw new AssertionError("forward");
            inverse.accept(state);
            if (!Arrays.equals(input, state)) throw new AssertionError("inverse after forward");
            inverse.accept(state);
            forward.accept(state);
            if (!Arrays.equals(input, state)) throw new AssertionError("forward after inverse");
        }
        for (var fn : java.util.List.of(forward, inverse)) {
            reject(fn, null);
            reject(fn, new long[count - 1]);
            reject(fn, new long[count + 1]);
            if (width < 64) {
                long[] invalid = new long[count];
                invalid[0] = 1;
                invalid[end] = mask + 1;
                reject(fn, invalid);
            }
        }
    }
}
