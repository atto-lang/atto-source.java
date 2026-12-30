import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.HashSet;

/** Bounded sequential specification; not a proof of ActorRuntime or concurrency. */
public final class ActorLeaseModel {
    // Four one-shot leases: heap/mailbox for each actor, plus independent shared storage.
    static final int[] SIZE = {2, 1, 2, 1, 1};
    static final int[] OWNER = {0, 0, 1, 1, 2};
    static final int LOCAL = 3, TOTAL = 4;
    // Each lease has two bits: 0 never issued, 1 active, 2 refunded.
    record State(int leases, int retired, long a, long b, long shared) {}
    static int status(State s, int i) { return (s.leases >>> (2*i)) & 3; }
    static int set(int bits, int i, int value) {
        return (bits & ~(3 << (2*i))) | (value << (2*i));
    }
    static boolean retired(State s, int i) { return (s.retired & (1 << i)) != 0; }
    static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    static State step(State s, int op) {
        int bits = s.leases, dead = s.retired;
        long[] charges = {s.a, s.b, s.shared};
        if (op < 5) {
            int i = op, owner = OWNER[i], size = SIZE[i];
            if (status(s,i) != 0 || retired(s,owner)
                    || (owner < 2 && charges[owner]+size > LOCAL)
                    || s.a+s.b+s.shared+size > TOTAL) return s;
            bits = set(bits,i,1); charges[owner] += size;
        } else if (op < 10) {
            int i = op-5;
            if (status(s,i) != 1) return s;
            bits = set(bits,i,2); charges[OWNER[i]] -= SIZE[i];
        } else {
            int owner = op-10;
            if (retired(s,owner)) return s;
            dead |= 1 << owner;
            for (int i=0;i<5;i++) if (OWNER[i]==owner && status(s,i)==1) {
                bits = set(bits,i,2); charges[owner] -= SIZE[i];
            }
        }
        return new State(bits,dead,charges[0],charges[1],charges[2]);
    }
    static boolean valid(State s) {
        long[] expected = new long[3];
        for (int i=0;i<5;i++) {
            int v = status(s,i);
            if (v==3 || (v==1 && retired(s,OWNER[i]))) return false;
            if (v==1) expected[OWNER[i]] += SIZE[i];
        }
        return expected[0]==s.a && expected[1]==s.b && expected[2]==s.shared
                && s.a<=LOCAL && s.b<=LOCAL && s.a+s.b+s.shared<=TOTAL;
    }
    static boolean admits(long used, long requested, long limit) {
        return used>=0 && requested>=0 && limit>=0 && used<=limit && requested<=limit-used;
    }
    public static void main(String[] args) {
        var start = new State(0,0,0,0,0);
        var seen = new HashSet<State>(); var queue = new ArrayDeque<State>();
        seen.add(start); queue.add(start);
        long transitions=0, noops=0, staleCloses=0;
        while (!queue.isEmpty()) {
            State s=queue.remove(); require(valid(s));
            for (int op=0;op<12;op++) {
                State n=step(s,op); transitions++; require(valid(n));
                if (n.equals(s)) noops++;
                if (op>=5 && op<10 && status(s,op-5)==2) {
                    require(n.equals(s)); staleCloses++;
                }
                int owner=op<5?OWNER[op]:op<10?OWNER[op-5]:op-10;
                if (owner!=0) require(s.a==n.a);
                if (owner!=1) require(s.b==n.b);
                if (owner!=2) require(s.shared==n.shared);
                if (seen.add(n)) queue.add(n);
            }
        }
        // Boundary arithmetic against independent arbitrary-precision oracle.
        long[] values={Long.MIN_VALUE,-1,0,1,2,Long.MAX_VALUE-2,Long.MAX_VALUE-1,Long.MAX_VALUE};
        int arithmetic=0;
        for (long u:values) for (long r:values) for (long l:values) {
            boolean oracle=u>=0 && r>=0 && l>=0 && BigInteger.valueOf(u)
                    .add(BigInteger.valueOf(r)).compareTo(BigInteger.valueOf(l))<=0;
            require(admits(u,r,l)==oracle); arithmetic++;
        }
        require(!valid(new State(1,1,2,0,0)));
        require(!valid(new State(0,0,1,0,0)));
        require(!valid(new State(3,0,0,0,0)));
        System.out.printf("states=%d transitions=%d noops=%d staleCloses=%d arithmetic=%d negativeControls=3%n",
                seen.size(),transitions,noops,staleCloses,arithmetic);
    }
}
