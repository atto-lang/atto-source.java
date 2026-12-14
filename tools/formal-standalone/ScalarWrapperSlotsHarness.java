package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;

public final class ScalarWrapperSlotsHarness {
    private static long cases, alias, dropped;
    private static void check(List<Integer> actuals,List<Integer> slots) {
        var got=ScalarWrapperSlots.project(actuals,slots);
        if(got.size()!=slots.size())throw new AssertionError("size");
        for(int i=0;i<slots.size();i++)if(got.get(i)!=actuals.get(slots.get(i)))
            throw new AssertionError("slot identity");
        if(slots.stream().distinct().count()<slots.size())alias++;
        if(slots.stream().distinct().count()<actuals.size())dropped++;
        cases++;
    }
    private static void walk(List<Integer> actuals,List<Integer> slots,int max) {
        check(actuals,slots);
        if(slots.size()==max)return;
        for(int i=0;i<actuals.size();i++) {
            slots.add(i);walk(actuals,slots,max);slots.removeLast();
        }
    }
    private static void deny(List<Integer> values,List<Integer> slots) {
        try { ScalarWrapperSlots.project(values,slots); }
        catch(IllegalArgumentException ok){return;}
        throw new AssertionError("accepted invalid slot plan");
    }
    public static void main(String[] args) {
        for(int n=0;n<=5;n++) {
            var actuals=new ArrayList<Integer>();
            for(int i=0;i<n;i++)actuals.add(1000+i);
            walk(actuals,new ArrayList<>(),5);
        }
        check(List.of(0,1,2,3,4,5,6,7),List.of(7,6,5,4,3,2,1,0));
        deny(List.of(1),List.of(-1));deny(List.of(1),List.of(1));
        deny(List.of(),List.of(0));deny(List.of(0,1,2,3,4,5,6,7,8),List.of());
        deny(List.of(1),List.of(0,0,0,0,0,0,0,0,0));
        System.out.printf("JAVA_WRAPPER_SLOTS_PASS cases=%d aliased=%d dropped=%d denials=5%n",cases,alias,dropped);
    }
}
