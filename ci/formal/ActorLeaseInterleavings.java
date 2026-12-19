import java.util.HashSet;
import java.util.Set;

/** Bounded two-phase transition model, not a Java memory-model or runtime proof. */
public final class ActorLeaseInterleavings {
    // Three concurrent operations: reserve heap(2), reserve mail(2), retire.
    // Each operation has read/check and commit phases, in program order.
    record State(int heap, int mail, boolean retired, int phase,
                 int admitted, int version, int heapVersion, int mailVersion) {}
    static final State INITIAL = new State(0, 0, false, 0, 0, 0, -1, -1);
    static boolean valid(State s) {
        return s.heap >= 0 && s.mail >= 0 && s.heap + s.mail <= 3
                && (!s.retired || (s.heap == 0 && s.mail == 0));
    }
    static State step(State s, int op, boolean revalidate) {
        int shift = 2 * op, p = (s.phase >>> shift) & 3;
        int phases = s.phase + (1 << shift);
        int h = s.heap, m = s.mail, a = s.admitted, v = s.version;
        int hv = s.heapVersion, mv = s.mailVersion;
        boolean dead = s.retired;
        if (op == 2) {
            if (p == 1 && !dead) { dead = true; h = 0; m = 0; v++; }
        } else if (p == 0) {
            if (!dead && h + m + 2 <= 3) a |= 1 << op;
            if (op == 0) hv = v; else mv = v;
        } else if ((a & (1 << op)) != 0) {
            int observedVersion = op == 0 ? hv : mv;
            // A stale read is safe only if the commit checks the current state.
            if (!revalidate || (observedVersion == v || (!dead && h + m + 2 <= 3))) {
                if (op == 0) h += 2; else m += 2;
                v++;
            }
        }
        return new State(h, m, dead, phases, a, v, hv, mv);
    }
    record Receipt(long schedules, long transitions, long invalidPrefixes, int states) {}
    static final class Search {
        long schedules, transitions, invalidPrefixes;
        final Set<State> states = new HashSet<>();
        void visit(State s, boolean revalidate) {
            states.add(s);
            if (!valid(s)) invalidPrefixes++;
            if (s.phase == 42) { schedules++; return; }
            for (int op = 0; op < 3; op++) {
                if (((s.phase >>> (2 * op)) & 3) >= 2) continue;
                transitions++;
                visit(step(s, op, revalidate), revalidate);
            }
        }
        Receipt receipt() { return new Receipt(schedules, transitions, invalidPrefixes, states.size()); }
    }
    public static void main(String[] args) {
        Search safe = new Search(), broken = new Search();
        safe.visit(INITIAL, true);
        broken.visit(INITIAL, false);
        Receipt a = safe.receipt(), b = broken.receipt();
        if (a.schedules != 90 || b.schedules != 90 || a.invalidPrefixes != 0
                || b.invalidPrefixes == 0) throw new AssertionError("unexpected model result");
        System.out.println("revalidated=" + a);
        System.out.println("unchecked-negative=" + b);
    }
}
