package dev.oreslang.types;

import java.util.*;
import static dev.oreslang.types.BorrowMirLoanReplayV3.*;

public final class BorrowMirLoanReadV3Smoke {
    private static Event event(int id, String op, int owner, int loan, boolean copy) {
        return new Event(id, op, owner, loan, copy);
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static boolean admits(List<Event> events) {
        try { replay(new Report(VERSION, false, false, List.of(new Trace("f", "SHADOW_MODEL_ONLY", events)))); return true; }
        catch (IllegalArgumentException ex) { return false; }
    }
    public static void main(String[] args) {
        int accepted = 0, rejected = 0, acquisitions = 0;
        for (int n = 1; n <= 4; n++) for (int mask = 0; mask < (1 << (2*n)); mask++) {
            var prefix = new ArrayList<Event>();
            prefix.add(event(1, "INIT", 1, 0, false));
            prefix.add(event(2, "INIT", 2, 0, false));
            int[] shared = new int[2], exclusive = new int[2], root = new int[n];
            boolean valid = true;
            for (int i = 0; i < n; i++) {
                int o = (mask >> (2*i)) & 1;
                boolean mut = ((mask >> (2*i+1)) & 1) != 0;
                root[i] = o+1;
                if (exclusive[o] != 0 || mut && shared[o] != 0) valid = false;
                if (mut) exclusive[o]++; else shared[o]++;
                prefix.add(event(prefix.size()+1, mut ? "BORROW_MUT" : "BORROW_SHARED", o+1, i+1, false));
            }
            if (!valid) continue;
            acquisitions++;
            // Test every owner and loan ID, including missing, mismatched and stale IDs.
            for (int o = 0; o <= 3; o++) for (int loan = 0; loan <= n+1; loan++) {
                for (boolean copy : new boolean[]{false, true}) {
                    var events = new ArrayList<>(prefix);
                    events.add(event(events.size()+1, loan == 0 ? "READ_OWNER_RETURN" : "READ_LOAN_RETURN", o, loan, copy));
                    for (int i = n-1; i >= 0; i--) events.add(event(events.size()+1, "END_BORROW", root[i], i+1, false));
                    events.add(event(events.size()+1, "RETURN", 0, 0, false));
                    boolean expected = copy && (loan == 0 ? o >= 1 && o <= 2 && exclusive[o-1] == 0 : loan <= n && root[loan-1] == o);
                    check(admits(events) == expected);
                    if (expected) accepted++; else rejected++;
                }
            }
        }
        var c = new Collector(); Object owner = new Object(), loan = new Object();
        c.begin("f", true); c.parameter(owner, false); c.borrow(owner, loan, true); c.selectedField(owner, loan); c.released(owner, loan); c.finish();
        check(replay(c.report()).equals(new Result(1,0,1)));
        var unknown = new Collector(); unknown.begin("f", true); unknown.parameter(owner,false); unknown.borrow(owner,loan,false); unknown.selectedField(owner,new Object()); unknown.finish();
        check(replay(unknown.report()).equals(new Result(0,1,0)));
        check(acquisitions == 52);
        System.out.println("PARAMETER_LOAN_READ_V3_PASS acquisitions="+acquisitions+" accepted="+accepted+" rejected="+rejected+" collector=2 MODEL_ONLY");
    }
}
