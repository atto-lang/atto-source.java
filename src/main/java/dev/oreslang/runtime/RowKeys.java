package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

/** The keys that one {@code InvertedArray.sort_by_key} has read, one for each row. */
public final class RowKeys {
    private final List<Object> keys = new ArrayList<>();

    public void add(Object key) { keys.add(key); }

    /** The row numbers in ascending order of their keys. Equal keys keep their order. */
    public int[] order() {
        return IntStream.range(0, keys.size()).boxed()
                .sorted((left, right) -> compare(keys.get(left), keys.get(right)))
                .mapToInt(Integer::intValue).toArray();
    }

    /**
     * The type checker gives all keys of a sort one type. {@link Double#compare} puts -0.0
     * before 0.0 and everything that is not a number last, as atto-spec asks.
     */
    private static int compare(Object left, Object right) {
        return switch (left) {
            case Double number -> Double.compare(number, ((Number) right).doubleValue());
            case Number number -> Long.compare(number.longValue(), ((Number) right).longValue());
            case Boolean bool -> Boolean.compare(bool, (Boolean) right);
            case String text -> texts(text, (String) right);
            default -> throw new IllegalStateException("a row cannot be sorted by " + left.getClass().getSimpleName());
        };
    }

    /** By code points. A surrogate belongs to one above every other character. */
    private static int texts(String left, String right) {
        for (int at = 0; at < left.length() && at < right.length(); at++) {
            char a = left.charAt(at), b = right.charAt(at);
            if (a == b) continue;
            boolean high = Character.isSurrogate(a);
            return high == Character.isSurrogate(b) ? a - b : high ? 1 : -1;
        }
        return left.length() - right.length();
    }
}
