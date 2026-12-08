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
        // Positive RETURN evidence with UNKNOWN must not admit a plan,
        // even if the other owner and its linear trace are fully modeled.
        var two=List.of(new Shape(16,8,false),new Shape(16,8,false));
        var trace=List.of(new Event(Kind.CREATE,0,-1),new Event(Kind.CREATE,1,-1),
                new Event(Kind.ESCAPE,0,-1),new Event(Kind.DROP,1,-1));
        int partial=0;
        for(int m=0;m<128;m++)for(int n=0;n<128;n++){
            if((m&UNKNOWN)==0&&(n&UNKNOWN)==0)continue;
            for(boolean complete:new boolean[]{false,true}){
                try{
                    planWithEscapeFacts(two,trace,64,64,new int[]{m,n},complete);
                    throw new AssertionError("mixed partial owner admitted");
                }catch(IllegalArgumentException ex){
                    check(ex.getMessage().startsWith("E_AGGREGATE_LIFETIME_PLACEMENT_V1:"));
                }
                partial++;
            }
        }
        check(partial==24576);
        check(planWithEscapeFacts(two,trace,64,64,new int[]{RETURN,0},true)
                .placements().get(0).storage()==Storage.ACTOR_HEAP);
        check(planWithEscapeFacts(two,trace,64,64,new int[]{RETURN,0},true)
                .placements().get(1).storage()==Storage.STACK);
        System.out.println("AGGREGATE_ESCAPE_PLACEMENT_PASS cases=2048 accepted=30 denied=2018 malformed=4 partial_mixed=24576");
    }
}
