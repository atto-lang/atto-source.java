package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.AggregateLifetimePlacement.*;

/** Bounded differential refinement: admitted evidence cannot broaden legacy placement. */
final class AggregateEscapeRefinementHarness {
    private static long cases, admitted, denied;
    private static final int[] MASKS={0,1,2,3,4,5,6,7,8,16,32,64,127,128,-1};
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static Event event(Kind k){return new Event(k,k==Kind.SUSPEND?-1:0,k==Kind.BORROW||k==Kind.RELEASE?0:-1);}
    private static void test(List<Event> trace){
        for(boolean dynamic:new boolean[]{false,true}){
            var shapes=List.of(new Shape(16,8,dynamic));
            Plan legacy=null;
            try{legacy=plan(shapes,trace,64,64);}catch(IllegalArgumentException expected){}
            boolean escaped=false,crossed=false,live=false;
            for(Event e:trace){
                if(e.kind()==Kind.CREATE)live=true;
                if(e.kind()==Kind.SUSPEND&&live)crossed=true;
                if(e.kind()==Kind.ESCAPE){escaped=true;live=false;}
                if(e.kind()==Kind.DROP)live=false;
            }
            for(int mask:MASKS)for(boolean complete:new boolean[]{false,true}){
                boolean compatible=switch(mask){
                    case 0 -> true;
                    case 1,2,3 -> escaped;
                    case 4 -> crossed;
                    case 5,6,7 -> escaped&&crossed;
                    default -> false;
                };
                boolean shouldAdmit=legacy!=null&&complete&&compatible;
                Plan actual=null;
                try{actual=planWithEscapeFacts(shapes,trace,64,64,new int[]{mask},complete);}
                catch(IllegalArgumentException expected){}
                check((actual!=null)==shouldAdmit,"admission mismatch: "+trace+" mask="+mask);
                if(actual!=null){check(actual.equals(legacy),"placement or layout broadened");admitted++;}
                else denied++;
                cases++;
            }
        }
    }
    private static void enumerate(ArrayList<Event> trace,int left){
        if(left==0){test(trace);return;}
        for(Kind k:Kind.values()){trace.add(event(k));enumerate(trace,left-1);trace.remove(trace.size()-1);}
    }
    public static void main(String[] args){
        for(int n=0;n<=5;n++)enumerate(new ArrayList<>(),n);
        check(cases==1176480L,"case inventory");
        check(admitted>0&&denied>0&&admitted+denied==cases,"nonvacuity/accounting");
        System.out.printf("AGGREGATE_ESCAPE_REFINEMENT_PASS cases=%d admitted=%d denied=%d%n",cases,admitted,denied);
    }
}
