package dev.oreslang.compiler;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import static dev.oreslang.compiler.AggregateLifetimePlacement.*;

final class AggregateAdmissionLimitsHarness {
    // Fails loudly if an oversized inventory is traversed or copied.
    static <T> List<T> untouchable(int n) {
        return new AbstractList<>() {
            @Override public int size(){ return n; }
            @Override public T get(int i){ throw new AssertionError("oversized inventory accessed"); }
        };
    }
    static void deny(String prefix,Runnable fn){
        try { fn.run(); throw new AssertionError("admitted invalid input"); }
        catch(IllegalArgumentException ex) {
            if(ex.getMessage()==null||!ex.getMessage().startsWith(prefix))throw new AssertionError(ex);
        }
    }
    public static void main(String[] args){
        String life="E_AGGREGATE_LIFETIME_PLACEMENT_V1:", layout="E_AGGREGATE_STACK_LAYOUT_V1:";
        deny(life,()->plan(untouchable(AggregateStackLayout.MAX_VALUES+1),List.of(),64,64));
        deny(life,()->plan(List.of(),untouchable(MAX_EVENTS+1),64,64));
        deny(life,()->plan(untouchable(1),List.of(),-1,64));
        deny(life,()->plan(List.of(),untouchable(1),64,AggregateStackLayout.MAX_BYTES+1));
        deny(layout,()->AggregateStackLayout.plan(untouchable(AggregateStackLayout.MAX_VALUES+1),64));
        deny(layout,()->AggregateStackLayout.plan(untouchable(1),-1));
        deny(life,()->plan(null,List.of(),64,64));
        deny(life,()->plan(List.of(),null,64,64));
        deny(life,()->plan(Arrays.asList((Shape)null),List.of(),64,64));
        deny(life,()->plan(List.of(),Arrays.asList((Event)null),64,64));
        deny(layout,()->AggregateStackLayout.plan(null,64));
        deny(layout,()->AggregateStackLayout.plan(Arrays.asList((AggregateStackLayout.Lifetime)null),64));
        if(plan(List.of(),List.of(),0,0).stack().bytes()!=0)throw new AssertionError("empty valid plan");
        if(AggregateStackLayout.plan(List.of(new AggregateStackLayout.Lifetime(0,1,64,64)),64).bytes()!=64)
            throw new AssertionError("exact budget boundary");
        System.out.println("AGGREGATE_ADMISSION_LIMITS_PASS denials=12 valid=2");
    }
}
