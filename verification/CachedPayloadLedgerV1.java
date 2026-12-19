// HOST_ONLY: serialized cached payload ledger; not Atto compiler or allocator execution.
public final class CachedPayloadLedgerV1 {
    private final long cap;
    private final long[] slots = new long[8];
    private long used;
    CachedPayloadLedgerV1(long cap) { this.cap = cap; }
    boolean publish(int i, long n, boolean rollback) {
        if (slots[i] != 0 || n <= 0 || used > cap || n > cap - used) return false;
        if (!rollback) { slots[i] = n; used += n; }
        return true;
    }
    boolean release(int i, boolean physicalFree) {
        if (slots[i] == 0 || !physicalFree) return false;
        used -= slots[i]; slots[i] = 0; return true;
    }
    void verify() {
        long total = 0;
        for (long n : slots) total = Math.addExact(total, n);
        if (used != total || used < 0 || used > cap) throw new AssertionError("ledger drift");
    }
    public static void main(String[] args) {
        long cases = 0;
        for (int cap = 0; cap <= 64; cap++) {
            CachedPayloadLedgerV1 a = new CachedPayloadLedgerV1(cap);
            long seed = 123456789L;
            for (int k = 0; k < 10000; k++) {
                seed = (1664525L * seed + 1013904223L) & 0xffffffffL;
                int i = (int)((seed >>> 16) & 7);
                long n = 1 + ((seed >>> 24) & 31);
                long before = a.used;
                if ((seed & 3) < 2) {
                    boolean rollback = (seed & 4) != 0;
                    boolean expected = a.slots[i] == 0 && before + n <= cap;
                    if (a.publish(i,n,rollback) != expected || a.used != (expected && !rollback ? before+n : before)) throw new AssertionError("publish");
                } else {
                    boolean freed = (seed & 4) != 0;
                    long old = a.slots[i];
                    if (a.release(i,freed) != (old != 0 && freed) || a.used != (freed ? before-old : before)) throw new AssertionError("release");
                }
                a.verify(); cases++;
            }
            for (int i = 0; i < a.slots.length; i++) a.release(i,true);
            a.verify(); if (a.used != 0) throw new AssertionError("final charge");
        }
        System.out.println("PASS cached ledger cases=" + cases);
    }
}
