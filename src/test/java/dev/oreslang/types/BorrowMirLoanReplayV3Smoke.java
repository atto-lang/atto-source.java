package dev.oreslang.types;

import java.util.*;
import static dev.oreslang.types.BorrowMirLoanReplayV3.*;

public final class BorrowMirLoanReplayV3Smoke {
    static Event e(int id,String op,int owner,int loan,boolean copy) { return new Event(id,op,owner,loan,copy); }
    static Report report(List<Event> v) { return new Report(VERSION,false,false,List.of(new Trace("f","SHADOW_MODEL_ONLY",v))); }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int accepted=0,rejected=0;
        // Every sequence of 1..4 acquisitions over two affine roots and two loan kinds.
        for(int n=1;n<=4;n++) for(int mask=0;mask<(1<<(2*n));mask++) {
            var v=new ArrayList<Event>();v.add(e(1,"INIT",1,0,false));v.add(e(2,"INIT",2,0,false));v.add(e(3,"INIT",3,0,true));
            int[] shared={0,0},mut={0,0}; boolean valid=true;
            for(int i=0;i<n;i++) {
                int root=(mask>>(2*i))&1;boolean exclusive=((mask>>(2*i+1))&1)!=0;
                if(mut[root]>0 || exclusive&&shared[root]>0) valid=false;
                if(exclusive)mut[root]++;else shared[root]++;
                v.add(e(v.size()+1,exclusive?"BORROW_MUT":"BORROW_SHARED",root+1,i+1,false));
            }
            v.add(e(v.size()+1,"READ_RETURN",3,0,true));
            for(int i=n-1;i>=0;i--)v.add(e(v.size()+1,"END_BORROW",((mask>>(2*i))&1)+1,i+1,false));
            v.add(e(v.size()+1,"RETURN",0,0,false));
            boolean got=true;try{check(replay(report(v)).loans()==n);}catch(IllegalArgumentException ex){got=false;}
            check(got==valid);if(got)accepted++;else rejected++;
        }
        var c=new Collector();Object owner=new Object(),copy=new Object(),loan=new Object();
        c.begin("f",true);c.parameter(owner,false);c.parameter(copy,true);c.borrow(owner,loan,false);c.selected(copy);c.released(owner,loan);c.finish();
        check(replay(c.report()).equals(new Result(1,0,1)));
        var base=c.report().traces().getFirst().events();
        var bad=new ArrayList<List<Event>>();
        bad.add(base.subList(0,base.size()-1));
        for(int i=0;i<base.size();i++){var x=new ArrayList<>(base);var v=x.get(i);x.set(i,e(v.ordinal()+1,v.op(),v.owner(),v.loan(),v.copy()));bad.add(x);}
        var wrong=new ArrayList<>(base);wrong.set(4,e(5,"END_BORROW",2,1,false));bad.add(wrong);
        for(var v:bad){boolean fail=false;try{replay(report(v));}catch(IllegalArgumentException ex){fail=true;}check(fail);}
        System.out.println("PARAMETER_LOAN_V3_PASS accepted="+accepted+" rejected="+rejected+" malformed="+bad.size()+" collector=1 MODEL_ONLY");
    }
}
