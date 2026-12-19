import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/** Single-owner host reference, not the compiler runtime or a zero-GC claim. */
public final class StableGeneratorArenaReplay {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private record Receipt(long arena, int slot, long generation) {}
    private static final class Arena {
        private static final AtomicLong ISSUER = new AtomicLong();
        private static long issue() {
            for (;;) {
                long old = ISSUER.get();
                if (old == Long.MAX_VALUE) throw new IllegalStateException("incarnations exhausted");
                if (ISSUER.compareAndSet(old, old + 1)) return old + 1;
            }
        }
        private final long identity = issue();
        private final int limit, cap;
        private final int[] size, offset, request, prev, next, fp, fq, vacant;
        private final long[] generation;
        private final boolean[] indexed;
        private final int[] heads = new int[17];
        private final byte[] bytes;
        private final ByteBuffer view;
        private int first = -1, last = -1, empty, mask, tail = 8, live, requested;
        private long watermark;
        Arena(int limit, int cap) {
            check(limit >= 8 && limit <= 1048576 && limit % 8 == 0 && cap >= 0 && cap <= 18724);
            this.limit = limit; this.cap = cap; empty = cap;
            size = new int[cap]; offset = new int[cap]; request = new int[cap];
            generation = new long[cap]; indexed = new boolean[cap]; vacant = new int[cap];
            prev = new int[cap]; next = new int[cap]; fp = new int[cap]; fq = new int[cap];
            for (int[] a : new int[][]{prev, next, fp, fq, heads}) Arrays.fill(a, -1);
            for (int i = 0; i < cap; i++) vacant[i] = cap - i - 1;
            bytes = new byte[limit]; view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        }
        private static int cls(int n) { check(n >= 56 && n <= 184 && n % 8 == 0); return (n - 56) / 8; }
        private void insert(int i) {
            check(size[i] != 0 && request[i] == 0 && !indexed[i]); int k = cls(size[i]);
            fp[i] = -1; fq[i] = heads[k]; if (fq[i] >= 0) fp[fq[i]] = i;
            heads[k] = i; indexed[i] = true; mask |= 1 << k;
        }
        private void remove(int i) {
            check(indexed[i]); int k = cls(size[i]);
            if (fp[i] >= 0) fq[fp[i]] = fq[i]; else heads[k] = fq[i];
            if (fq[i] >= 0) fp[fq[i]] = fp[i];
            fp[i] = fq[i] = -1; indexed[i] = false; if (heads[k] < 0) mask &= ~(1 << k);
        }
        private int link(int p, int off, int n) {
            check(empty > 0); int i = vacant[--empty]; check(size[i] == 0);
            offset[i] = off; size[i] = n; prev[i] = p; next[i] = p < 0 ? first : next[p];
            if (p >= 0) next[p] = i; else first = i;
            if (next[i] >= 0) prev[next[i]] = i; else last = i; return i;
        }
        private void unlink(int i) {
            check(size[i] != 0 && request[i] == 0 && !indexed[i] && empty < cap);
            int p = prev[i], q = next[i]; if (p >= 0) next[p] = q; else first = q;
            if (q >= 0) prev[q] = p; else last = p;
            size[i] = offset[i] = 0; generation[i] = 0; prev[i] = next[i] = -1; vacant[empty++] = i;
        }
        private void merge(int l, int r) {
            check(next[l] == r && request[l] == 0 && request[r] == 0 && !indexed[l] && !indexed[r]);
            size[l] += size[r]; check(size[l] <= 184); unlink(r);
        }
        private int resolve(Receipt r) {
            if (r == null || r.arena != identity || r.slot < 0 || r.slot >= cap || r.generation == 0) return -1;
            return request[r.slot] != 0 && generation[r.slot] == r.generation ? r.slot : -1;
        }
        Receipt alloc(int c) {
            if (c < 0 || c > 16 || watermark == 0xffffffffL) return null;
            int n = 56 + 8*c, eligible = mask & (-1 << c), i;
            if (eligible != 0) { i = heads[Integer.numberOfTrailingZeros(eligible)]; remove(i); }
            else { if (empty == 0 || n > limit - tail) return null; i = link(last, tail, n); tail += n; }
            int rem = size[i] - n;
            if (rem >= 56 && empty > 0) {
                size[i] = n; int r = link(i, offset[i] + n, rem), q = next[r];
                if (q >= 0 && request[q] == 0 && size[q] + rem <= 184) { remove(q); merge(r, q); } insert(r);
            }
            request[i] = n; generation[i] = ++watermark; live += size[i]; requested += n;
            return new Receipt(identity, i, watermark);
        }
        boolean close(Receipt r) {
            int i = resolve(r); if (i < 0) return false;
            Arrays.fill(bytes, offset[i], offset[i] + size[i], (byte)0);
            live -= size[i]; requested -= request[i]; request[i] = 0; generation[i] = 0;
            int p = prev[i]; if (p >= 0 && request[p] == 0 && size[p] + size[i] <= 184) { remove(p); merge(p, i); i = p; }
            int q = next[i]; if (q >= 0 && request[q] == 0 && size[i] + size[q] <= 184) { remove(q); merge(i, q); }
            insert(i); return true;
        }
        private int address(Receipt r, int s) { int i = resolve(r); return i >= 0 && s >= 0 && s < (request[i] - 56)/8 ? offset[i] + 56 + 8*s : -1; }
        boolean write(Receipt r, int s, long value) { int p = address(r,s); if (p < 0) return false; view.putLong(p,value); return true; }
        String read(Receipt r, int s) { int p = address(r,s); return p < 0 ? "-" : Long.toUnsignedString(view.getLong(p)); }
        int trim() { int i = last; if (i < 0 || request[i] != 0) return 0; int n = size[i]; tail = offset[i]; remove(i); unlink(i); return n; }
        int[] usage() { return new int[]{requested, live, tail - 8 - live, tail - 8}; }
        void audit() {
            boolean[] physical = new boolean[cap], free = new boolean[cap], v = new boolean[cap];
            int p = -1, off = 8, l = 0, r = 0, bits = 0;
            for (int i = first; i >= 0; i = next[i]) {
                check(i < cap && !physical[i]); physical[i] = true;
                check(prev[i] == p && offset[i] == off && size[i] <= tail - off); cls(size[i]);
                if (request[i] != 0) {
                    cls(request[i]); check(request[i] <= size[i] && generation[i] > 0 && generation[i] <= watermark && !indexed[i]);
                    for (int j = 0; j < cap; j++) if (j != i && request[j] != 0) check(generation[j] != generation[i]);
                    l += size[i]; r += request[i];
                } else {
                    check(indexed[i] && generation[i] == 0); if (p >= 0 && request[p] == 0) check(size[p] + size[i] > 184);
                    for (int j = off; j < off + size[i]; j++) check(bytes[j] == 0);
                } off += size[i]; p = i;
            }
            check(p == last && off == tail && tail <= limit && l == live && r == requested);
            for (int k = 0; k < 17; k++) { p = -1; if (heads[k] >= 0) bits |= 1 << k;
                for (int i = heads[k]; i >= 0; i = fq[i]) { check(i < cap && !free[i] && indexed[i] && request[i] == 0 && cls(size[i]) == k && fp[i] == p); free[i] = true; p = i; }
            }
            check(bits == mask && empty >= 0 && empty <= cap);
            for (int j = 0; j < empty; j++) { int i = vacant[j]; check(i >= 0 && i < cap && !v[i]); v[i] = true; }
            for (int i = 0; i < cap; i++) check(physical[i] != v[i] && physical[i] == (size[i] != 0) && free[i] == indexed[i]);
        }
    }
    private static Receipt get(ArrayList<Receipt> a, int i) { return i >= 0 && i < a.size() ? a.get(i) : null; }
    private static String bit(boolean b) { return b ? "1" : "0"; }
    public static void main(String[] args) throws Exception {
        Arena a = null, foreign = new Arena(64,1); Receipt f = foreign.alloc(0);
        ArrayList<Receipt> receipts = new ArrayList<>(); int profiles = 0, operations = 0;
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            if (line.isEmpty() || line.startsWith("#")) continue; String[] w = line.split(" ");
            if (w[0].equals("arena")) { if (a != null) check(Arrays.equals(a.usage(), new int[4])); a = new Arena(Integer.parseInt(w[1]),Integer.parseInt(w[2])); receipts.clear(); profiles++; continue; }
            check(a != null); int i = w[0].equals("trim") || w[0].equals("foreign") ? -1 : Integer.parseInt(w[1]);
            Receipt r = get(receipts,i); String actual;
            switch (w[0]) {
                case "alloc" -> { check(i == receipts.size()); r = a.alloc(Integer.parseInt(w[2])); receipts.add(r); actual = bit(r != null); }
                case "close" -> actual = bit(a.close(r));
                case "read" -> actual = a.read(r,Integer.parseInt(w[2]));
                case "write" -> actual = bit(a.write(r,Integer.parseInt(w[2]),Long.parseUnsignedLong(w[3])));
                case "trim" -> actual = Integer.toString(a.trim());
                case "foreign" -> actual = bit(a.close(f));
                default -> throw new AssertionError(line);
            }
            if (!actual.equals(w[w.length-5])) throw new AssertionError(line + " actual=" + actual);
            int[] expected = new int[4]; for (int j = 0; j < 4; j++) expected[j] = Integer.parseInt(w[w.length-4+j]);
            if (!Arrays.equals(a.usage(),expected)) throw new AssertionError(line + " usage mismatch"); a.audit(); operations++;
        }
        check(profiles == 5 && operations == 10421 && Arrays.equals(a.usage(),new int[4]));
        check(foreign.close(f) && foreign.trim() == 56); foreign.audit();
        Arena end = new Arena(72,1); end.watermark = 0xfffffffdL;
        Receipt old = end.alloc(1); check(old.generation == 0xfffffffeL && end.write(old,0,-1L) && end.close(old) && end.trim()==64);
        Receipt now = end.alloc(1); check(now.slot == old.slot && now.generation == 0xffffffffL && end.read(now,0).equals("0"));
        check(!end.close(old) && !end.write(old,0,7) && end.read(old,0).equals("-") && end.alloc(1)==null);
        check(end.close(now) && end.trim()==64 && end.alloc(1)==null); end.audit();
        System.out.println("STABLE_JAVA_REPLAY_PASS profiles="+profiles+" operations="+operations+" exhaustion=pass");
    }
}
