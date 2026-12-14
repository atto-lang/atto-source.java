package dev.oreslang.types;

import java.util.*;
import static dev.oreslang.types.BorrowMirLoanReplayV3.*;

public final class BorrowMirLoanWriteV3Smoke {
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
            prefix.add(event(3, "INIT", 3, 0, true));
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
                    events.add(event(events.size()+1, "WRITE_LOAN", o, loan, copy));
                    events.add(event(events.size()+1, "READ_RETURN", 3, 0, true));
                    for (int i = n-1; i >= 0; i--) events.add(event(events.size()+1, "END_BORROW", root[i], i+1, false));
                    events.add(event(events.size()+1, "RETURN", 0, 0, false));
                    boolean expected = copy && loan >= 1 && loan <= n && root[loan-1] == o && ((mask >> (2*(loan-1)+1)) & 1) != 0;
                    check(admits(events) == expected);
                    if (expected) accepted++; else rejected++;
                }
            }
        }
        var c = new Collector(); Object owner = new Object(), loan = new Object();
        c.begin("f", true); c.parameter(owner, false); c.borrow(owner, loan, true); c.writeField(owner, loan); c.selectedField(owner, loan); c.released(owner, loan); c.finish();
        check(replay(c.report()).equals(new Result(1,0,1)));
        var unknown = new Collector(); unknown.begin("f", true); unknown.parameter(owner,false); unknown.borrow(owner,loan,false); unknown.writeField(owner,new Object()); unknown.finish();
        check(replay(unknown.report()).equals(new Result(0,1,0)));
        var base = new ArrayList<>(c.report().traces().getFirst().events());
        // Move the write past selection or release; renumber so only phase is wrong.
        for (int destination : new int[]{3,4}) {
            var moved = new ArrayList<>(base);
            Event write = moved.remove(2); moved.add(destination,write);
            for(int i=0;i<moved.size();i++) { var x=moved.get(i); moved.set(i,event(i+1,x.op(),x.owner(),x.loan(),x.copy())); }
            check(!admits(moved));
        }
        var late = new ArrayList<>(base);
        late.add(3,event(4,"BORROW_SHARED",1,2,false));
        for(int i=0;i<late.size();i++){var x=late.get(i);late.set(i,event(i+1,x.op(),x.owner(),x.loan(),x.copy()));}
        check(!admits(late));
        // Independent valid second owner would otherwise admit a late loan.
        check(!admits(List.of(event(1,"INIT",1,0,false),event(2,"INIT",2,0,false),event(3,"BORROW_MUT",1,1,false),event(4,"WRITE_LOAN",1,1,true),event(5,"BORROW_SHARED",2,2,false),event(6,"READ_LOAN_RETURN",1,1,true),event(7,"END_BORROW",1,1,false),event(8,"END_BORROW",2,2,false),event(9,"RETURN",0,0,false))));
        check(acquisitions == 52);
        System.out.println("PARAMETER_LOAN_WRITE_V3_PASS acquisitions="+acquisitions+" accepted="+accepted+" rejected="+rejected+" collector=2 phase_controls=4 MODEL_ONLY");
    }
}
