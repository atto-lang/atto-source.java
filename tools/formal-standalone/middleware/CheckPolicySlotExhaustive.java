import dev.oreslang.runtime.SupervisorMiddlewarePolicySlot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Bounded sequential refinement against an independent lease-ledger oracle. */
public final class CheckPolicySlotExhaustive {
    private static final int DEPTH = 6;
    private static long traces, transitions;
    private static void require(boolean b) { if (!b) throw new AssertionError("slot refinement mismatch"); }
    private static void replay(int[] ops, int maxGenerations, int maxPins) {
        var slot = new SupervisorMiddlewarePolicySlot<>(1L,1L,maxGenerations,maxPins);
        long current = 1;
        var live = new long[2];
        var leases = new ArrayList<SupervisorMiddlewarePolicySlot<Long>.Lease>();
        leases.add(null); leases.add(null);
        for (int op : ops) {
            if (op < 2) {
                int index = op;
                if (live[index] != 0) continue;
                int pins = (live[0] == 0 ? 0 : 1) + (live[1] == 0 ? 0 : 1);
                boolean accepted = false;
                try { leases.set(index,slot.acquire()); accepted = true; }
                catch (IllegalStateException expected) { /* full */ }
                require(accepted == (pins < maxPins));
                if (accepted) live[index] = current;
            } else if (op < 4) {
                int index = op - 2;
                if (leases.get(index) == null) continue;
                boolean accepted = false;
                try { leases.get(index).releaseAfterCleanup(); accepted = true; }
                catch (IllegalStateException expected) { /* already released */ }
                require(accepted == (live[index] != 0));
                live[index] = 0;
            } else {
                long expected = op == 4 ? current : current - 1;
                var projected = new HashSet<Long>();
                for(long g : live) if(g != 0) projected.add(g);
                projected.add(current + 1);
                boolean valid = op == 4 && projected.size() <= maxGenerations;
                require(slot.publish(expected,current+1) == valid);
                if (valid) current++;
            }
            var retained = new HashSet<Long>(); retained.add(current);
            int pins = 0;
            for(int i=0;i<2;i++) if(live[i]!=0) {
                pins++; retained.add(live[i]);
                require(leases.get(i).generation()==live[i] && leases.get(i).policy()==live[i]);
            }
            require(slot.generation()==current && slot.activePins()==pins && slot.retainedGenerations()==retained.size());
            for(long g=1;g<=current;g++) require(slot.retains(g)==retained.contains(g));
            transitions++;
        }
        traces++;
    }
    private static void enumerate(int[] ops,int at,int g,int p) {
        if(at==ops.length) { replay(ops,g,p); return; }
        for(int i=0;i<6;i++) { ops[at]=i; enumerate(ops,at+1,g,p); }
    }
    public static void main(String[] args) {
        for(int g=1;g<=3;g++) for(int p=1;p<=2;p++) enumerate(new int[DEPTH],0,g,p);
        require(traces==279936);
        System.out.printf("PASS: %d schedules; %d checked transitions%n",traces,transitions);
    }
}
