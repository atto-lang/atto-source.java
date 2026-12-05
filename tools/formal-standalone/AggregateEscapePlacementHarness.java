package dev.oreslang.compiler;
import java.util.List;
import static dev.oreslang.compiler.AggregateLifetimePlacement.*;
final class AggregateEscapePlacementHarness {
    static void check(boolean ok){if(!ok)throw new AssertionError("escape placement oracle mismatch");}
    static Event e(Kind k){return new Event(k,k==Kind.SUSPEND?-1:0,-1);}
    public static void main(String[] args){
        int cases=0,accepted=0,denied=0;
        for(int mask=0;mask<128;mask++)for(boolean complete:new boolean[]{false,true})
        for(boolean dynamic:new boolean[]{false,true})for(boolean escape:new boolean[]{false,true})
        for(boolean suspend:new boolean[]{false,true}){
            var shapes=List.of(new Shape(16,8,dynamic));
            var trace=suspend?List.of(e(Kind.CREATE),e(Kind.SUSPEND),e(escape?Kind.ESCAPE:Kind.DROP)):
                List.of(e(Kind.CREATE),e(escape?Kind.ESCAPE:Kind.DROP));
            // Independently enumerate supported masks rather than duplicate the bit test.
            boolean supported=switch(mask){
                case 0 -> true;
                case 1,2,3 -> escape;
                case 4 -> suspend;
                case 5,6,7 -> escape&&suspend;
                default -> false;
            };
            Storage expected=complete&&supported?(dynamic||escape?Storage.ACTOR_HEAP:suspend?Storage.CONTINUATION:Storage.STACK):null;
            Storage actual=null;
            try{actual=planWithEscapeFacts(shapes,trace,64,64,new int[]{mask},complete).placements().get(0).storage();}
            catch(IllegalArgumentException ex){check(ex.getMessage().startsWith("E_AGGREGATE_LIFETIME_PLACEMENT_V1:"));}
            check(actual==expected);cases++;if(actual==null)denied++;else accepted++;
        }
        check(cases==2048&&accepted==30&&denied==2018);
        for(int[] bad:new int[][]{null,new int[0],new int[]{128},new int[]{-1}}){
            try{planWithEscapeFacts(List.of(new Shape(16,8,false)),List.of(e(Kind.CREATE),e(Kind.DROP)),64,64,bad,true);
                throw new AssertionError("malformed accepted");}catch(IllegalArgumentException expected){}
        }
        System.out.println("AGGREGATE_ESCAPE_PLACEMENT_PASS cases=2048 accepted=30 denied=2018 malformed=4");
    }
}
