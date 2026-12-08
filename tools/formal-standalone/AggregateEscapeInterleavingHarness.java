package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.AggregateLifetimePlacement.*;

/** Compare actual two-owner placement against an independent event-position oracle. */
final class AggregateEscapeInterleavingHarness {
    // All orderings of two CREATE/terminal pairs that preserve each owner's order.
    private static final int[][] ORDERS={{0,1,2,3},{0,2,1,3},{0,2,3,1},
            {2,3,0,1},{2,0,3,1},{2,0,1,3}};
    private static void require(boolean ok){if(!ok)throw new AssertionError("placement mismatch");}
    private static Event event(Kind k,int i){return new Event(k,i,-1);}
    private static void reject(List<Shape> shapes,List<Event> trace,int[] facts,String reason){
        try {planWithEscapeFacts(shapes,trace,64,64,facts,true);}
        catch(IllegalArgumentException expected){require(expected.getMessage().equals("E_AGGREGATE_LIFETIME_PLACEMENT_V1: "+reason));return;}
        throw new AssertionError("invalid trace admitted");
    }
    public static void main(String[] args){
        int accepted=0,rejected=0;
        for(int[] order:ORDERS)for(int suspension=0;suspension<=4;suspension++)
        for(int escape=0;escape<4;escape++)for(int dyn=0;dyn<4;dyn++){
            List<Shape> shapes=List.of(new Shape(16,8,(dyn&1)!=0),new Shape(24,8,(dyn&2)!=0));
            List<Event> trace=new ArrayList<>();
            int[] create=new int[2],end=new int[2];
            int at=-1;
            for(int pos=0;pos<=4;pos++){
                if(pos==suspension){at=trace.size();trace.add(event(Kind.SUSPEND,-1));}
                if(pos==4)break;
                int token=order[pos],owner=token/2;
                if(token%2==0){create[owner]=trace.size();trace.add(event(Kind.CREATE,owner));}
                else{end[owner]=trace.size();trace.add(event((escape&(1<<owner))!=0?Kind.ESCAPE:Kind.DROP,owner));}
            }
            for(int a=0;a<8;a++)for(int b=0;b<8;b++){
                int[] facts={a,b}; boolean valid=true;
                Storage[] want=new Storage[2];
                for(int i=0;i<2;i++){
                    boolean esc=(escape&(1<<i))!=0, crosses=create[i]<at&&at<end[i];
                    // Oracle classifies each supported mask by enumeration, not a bit test.
                    boolean supported=switch(facts[i]){
                        case 0 -> true; case 1,2,3 -> esc; case 4 -> crosses;
                        case 5,6,7 -> esc&&crosses; default -> false;
                    };
                    valid &= supported;
                    want[i]=esc||(dyn&(1<<i))!=0?Storage.ACTOR_HEAP:crosses?Storage.CONTINUATION:Storage.STACK;
                }
                Plan p;
                try{p=planWithEscapeFacts(shapes,trace,64,64,facts,true);}
                catch(IllegalArgumentException e){require(!valid);rejected++;continue;}
                require(valid);accepted++;
                for(int i=0;i<2;i++){
                    Placement actual=p.placements().get(i);
                    require(actual.owner()==i&&actual.storage()==want[i]);
                    require(actual.lifetime().begin()==create[i]&&actual.lifetime().end()==end[i]+1);
                }
                for(var layout:List.of(p.stack(),p.continuation())){
                    require(layout.bytes()<=64);
                    for(var s:layout.slots())require(s.offset()%s.lifetime().alignment()==0&&s.offset()+s.lifetime().bytes()<=layout.bytes());
                    var slots=layout.slots();
                    if(slots.size()==2){var x=slots.get(0);var y=slots.get(1);
                        boolean live=x.lifetime().begin()<y.lifetime().end()&&y.lifetime().begin()<x.lifetime().end();
                        require(!live||x.offset()+x.lifetime().bytes()<=y.offset()||y.offset()+y.lifetime().bytes()<=x.offset());}
                }
            }
        }
        var shapes=List.of(new Shape(16,8,false),new Shape(24,8,false));
        var start=List.of(event(Kind.CREATE,0),event(Kind.CREATE,1),new Event(Kind.BORROW,0,7));
        var badEvents=List.of(new Event(Kind.RELEASE,1,7),new Event(Kind.BORROW,1,7),event(Kind.SUSPEND,-1),event(Kind.DROP,0),event(Kind.ESCAPE,0));
        var reasons=List.of("unmatched loan release","duplicate loan identity","loan across suspension","retirement with live loan","retirement with live loan");
        for(int i=0;i<badEvents.size();i++){
            var bad=badEvents.get(i);
            var trace=new ArrayList<>(start);trace.add(bad);trace.add(new Event(Kind.RELEASE,0,7));trace.add(event(Kind.DROP,0));trace.add(event(Kind.DROP,1));reject(shapes,trace,new int[]{0,0},reasons.get(i));
        }
        var good=new ArrayList<>(start);good.add(new Event(Kind.RELEASE,0,7));good.add(event(Kind.SUSPEND,-1));good.add(event(Kind.DROP,0));good.add(event(Kind.ESCAPE,1));
        require(planWithEscapeFacts(shapes,good,64,64,new int[]{4,5},true).placements().get(0).storage()==Storage.CONTINUATION);
        require(accepted+rejected==30720);
        System.out.println("AGGREGATE_ESCAPE_INTERLEAVING_PASS cases="+(accepted+rejected)+" accepted="+accepted+" denied="+rejected+" invalid_loans=5 valid_loan=1");
    }
}
