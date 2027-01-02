package dev.oreslang.fp64.dense;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;

/**
 * One exclusive frame per invocation. The host owns the backing slice and
 * can reuse it after return. No guest addresses escape the generated entry.
 */
final class Frame {
    static final int MAX_BYTES = 1 << 20;

    static final class Fault extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int code;

        Fault(int code) {
            super(null, null, false, false);
            this.code = code;
        }
    }

    private final ByteBuffer bytes;
    private int used;
    private int limit;

    Frame(byte[] storage, int offset, int capacity) {
        Objects.checkFromIndexSize(offset, capacity, storage.length);
        bytes = ByteBuffer.wrap(storage, offset, capacity).slice().order(ByteOrder.LITTLE_ENDIAN);
    }

    void begin(long budget) {
        if (budget < 0 || budget > MAX_BYTES || budget > bytes.capacity()) throw new Fault(3);
        limit = (int) budget;
        used = 0;
        int base = bytes.arrayOffset();
        Arrays.fill(bytes.array(), base, base + limit, (byte) 0);
    }

    long reserve(long size) {
        if (size < 0 || size > limit - used) throw new Fault(3);
        int start = used;
        used += (int) size;
        return start;
    }

    private int slot(long address, int width) {
        if (address < 0 || address > used - width) throw new Fault(10);
        return (int) address;
    }

    long integer(long p) { return bytes.getLong(slot(p, 8)); }
    double floating(long p) { return bytes.getDouble(slot(p, 8)); }
    boolean flag(long p) { return bytes.get(slot(p, 1)) != 0; }
    void put(long p, long v) { bytes.putLong(slot(p, 8), v); }
    void put(long p, double v) { bytes.putDouble(slot(p, 8), v); }
    void put(long p, boolean v) { bytes.put(slot(p, 1), (byte) (v ? 1 : 0)); }

    long cell(long array, long index) {
        if (index < 0 || index >= integer(array)) throw new Fault(10);
        return Math.addExact(integer(array + 16), Math.multiplyExact(index, 8L));
    }

    // Capacity and offsets come exclusively from checked IR operations.
    // Extend the last allocation in place or copy the live prefix once.
    long storage(long array, long count, boolean grow) {
        long length = integer(array);
        long capacity = integer(array + 8);
        long data = integer(array + 16);
        if (count < length || count > limit / 8) throw new Fault(3);
        if (grow && data + capacity * 8 == used) {
            reserve((count - capacity) * 8);
            return data;
        }
        int size = Math.toIntExact(Math.multiplyExact(length, 8L));
        int from = slot(data, size);
        int next = (int) reserve(count * 8);
        int base = bytes.arrayOffset();
        System.arraycopy(bytes.array(), base + from, bytes.array(), base + next, size);
        return next;
    }
}
