package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Experimental bounded logical aggregate storage layout. Times are half-open
 * [begin,end) at explicit lifetime boundaries, not source statement numbers.
 * Callers must independently prove eligibility, including loans, drops and
 * suspension. No physical ABI/frame-size or source-lowering claim.
 */
final class AggregateStackLayout {
    private AggregateStackLayout() {}
    static final int MAX_BYTES=65536, MAX_VALUES=256, MAX_ALIGNMENT=64;
    record Lifetime(int begin,int end,int bytes,int alignment) {}
    record Slot(Lifetime lifetime,int offset) {}
    record Layout(List<Slot> slots,int bytes,int alignment) {
        Layout { slots=List.copyOf(slots); }
    }
    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("E_AGGREGATE_STACK_LAYOUT_V1: "+reason);
    }
    private static int align(int n,int a) {
        return Math.addExact(n,a-1)&-a;
    }
    static Layout plan(List<Lifetime> input,int budget) {
        if(input==null)throw deny("null inventory");
        if(budget<0||budget>MAX_BYTES||input.size()>MAX_VALUES)throw deny("inventory or budget");
        final List<Lifetime> values;
        try {
            values=List.copyOf(input);
        } catch(NullPointerException invalid) {
            throw deny("null inventory entry");
        }
        if(values.size()>MAX_VALUES)throw deny("inventory or budget");
        var order=new ArrayList<Integer>();
        int maxAlign=1;
        for(int i=0;i<values.size();i++){
            Lifetime v=values.get(i);
            if(v.begin()<0||v.end()<=v.begin()||v.bytes()<=0||v.bytes()>MAX_BYTES
                    ||v.alignment()<=0||v.alignment()>MAX_ALIGNMENT
                    ||Integer.bitCount(v.alignment())!=1)throw deny("invalid lifetime or layout");
            maxAlign=Math.max(maxAlign,v.alignment());order.add(i);
        }
        order.sort(Comparator.comparingInt((Integer i)->values.get(i).begin()).thenComparingInt(i->i));
        var live=new ArrayList<Slot>();
        Slot[] result=new Slot[values.size()];
        int peak=0;
        for(int id:order){
            Lifetime v=values.get(id);
            live.removeIf(s->s.lifetime().end()<=v.begin());
            live.sort(Comparator.comparingInt(Slot::offset));
            int start=0;
            for(Slot s:live){
                start=align(start,v.alignment());
                if(start<=s.offset()&&v.bytes()<=s.offset()-start)break;
                start=Math.max(start,s.offset()+s.lifetime().bytes());
            }
            start=align(start,v.alignment());
            if(start>budget||v.bytes()>budget-start)throw deny("payload budget");
            int end=start+v.bytes();
            peak=Math.max(peak,end);
            // Charge alignment padding for the enclosing storage object.
            if(align(peak,maxAlign)>budget)throw deny("aligned payload budget");
            Slot slot=new Slot(v,start);live.add(slot);result[id]=slot;
        }
        return new Layout(List.of(result),align(peak,maxAlign),maxAlign);
    }
}
