package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.Objects;

/** Serialized descriptor-local byte framing. The broker retains unread tails;
 * the existing StdinLeaseHost validates UTF-8 and owns physical tickets. */
public final class StdinByteFramer {
    public enum Status { NEED_INPUT, RECORD, EOF, QUOTA, BUSY }
    public record Step(Status status, int consumed) {}
    private final byte[] buffer;
    private int used, length;
    private boolean ready, ended, failed;

    public StdinByteFramer(int limit) {
        if (limit < 1 || limit > 65536) throw new IllegalArgumentException("stdin record quota");
        buffer = new byte[limit + 1];
    }
    private void clear() {
        Arrays.fill(buffer, 0, used, (byte)0);
        used = length = 0;
        ready = false;
    }
    private Status quota() { clear(); failed = true; return Status.QUOTA; }
    /** Consumes at most one record. No reference to input is retained. */
    public Step feed(byte[] input, int offset, int count) {
        Objects.checkFromIndexSize(offset, count, input.length);
        if (failed) return new Step(Status.QUOTA, 0);
        if (ready) return new Step(Status.BUSY, 0);
        if (ended) return new Step(Status.EOF, 0);
        int limit = buffer.length - 1;
        for (int i = 0; i < count; i++) {
            byte b = input[offset + i];
            if (b == 10) {
                length = used - (used > 0 && buffer[used - 1] == 13 ? 1 : 0);
                ready = true;
                return new Step(Status.RECORD, i + 1);
            }
            if (used == buffer.length || (used == limit && b != 13))
                return new Step(quota(), i + 1);
            buffer[used++] = b;
        }
        return new Step(Status.NEED_INPUT, count);
    }
    public Status finish() {
        if (failed) return Status.QUOTA;
        if (ready) return Status.BUSY;
        if (ended) return Status.EOF;
        ended = true;
        if (used == 0) return Status.EOF;
        if (used == buffer.length) return quota();
        length = used; ready = true;
        return Status.RECORD;
    }
    public boolean hasRecord() { return ready; }
    /** Caller owns returned copy, or null if no record is staged. */
    public byte[] record() { return ready ? Arrays.copyOf(buffer, length) : null; }
    public boolean acknowledge() {
        if (!ready) return false;
        clear(); return true;
    }
}
