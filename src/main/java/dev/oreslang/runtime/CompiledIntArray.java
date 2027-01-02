package dev.oreslang.runtime;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/** A compiled {@code Array<int>}, without one object per element. */
public final class CompiledIntArray extends AbstractList<Object> implements RandomAccess {
    private long[] values = new long[16];
    private int size;

    public void append(long value) {
        if (size == values.length) values = Arrays.copyOf(values, Math.addExact(size, Math.max(16, size >> 1)));
        values[size++] = value;
    }

    public long at(long index) { return values[Objects.checkIndex(Math.toIntExact(index), size)]; }

    /** One element of any compiled array of ints. */
    public static long at(List<?> list, long index) {
        return list instanceof CompiledIntArray ints ? ints.at(index)
                : ((Number) list.get(Math.toIntExact(index))).longValue();
    }

    @Override public Object get(int index) { return at(index); }
    @Override public int size() { return size; }
}
