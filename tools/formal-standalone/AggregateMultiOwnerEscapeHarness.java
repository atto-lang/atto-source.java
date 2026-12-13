package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.AggregateLifetimePlacement.*;

/** Two-owner differential check: a boundary fact cannot borrow another owner's evidence. */
final class AggregateMultiOwnerEscapeHarness {
    private static final int[] MASKS={0,1,2,3,4,5,6,7,8,16,32,64,128,-1};
    private static long traces,valid,cases,admitted,denied;
    private static final List<Event> ALPHABET=alphabet();
    private static List<Event> alphabet(){
        var a=new ArrayList<Event>();
        for(int owner=0;owner<2;owner++)for(Kind k:Kind.values()){
            if(k!=Kind.SUSPEND)a.add(new Event(k,owner,k==Kind.BORROW||k==Kind.RELEASE?owner:-1));
        }
        a.add(new Event(Kind.SUSPEND,-1,-1));
        return List.copyOf(a);
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static boolean compatible(List<Event> trace,int owner,int mask){
        int start=-1,end=-1;boolean escape=false;
        for(int i=0;i<trace.size();i++){
            var e=trace.get(i);
            if(e.owner()!=owner)continue;
            if(e.kind()==Kind.CREATE)start=i;
            if(e.kind()==Kind.DROP||e.kind()==Kind.ESCAPE){end=i;escape=e.kind()==Kind.ESCAPE;}
        }
        boolean suspend=false;
        for(int i=start+1;i<end;i++)suspend|=trace.get(i).kind()==Kind.SUSPEND;
        return switch(mask){case 0->true;case 1,2,3->escape;case 4->suspend;
            case 5,6,7->escape&&suspend;default->false;};
    }
    private static Plan attempt(List<Shape> shapes,List<Event> trace,int[] masks,boolean complete){
        try{return planWithEscapeFacts(shapes,trace,64,64,masks,complete);}
        catch(IllegalArgumentException expected){return null;}
    }
    private static void test(List<Event> trace){
        traces++;
        var fixed=List.of(new Shape(16,8,false),new Shape(24,8,false));
        Plan baseline;
        try{baseline=plan(fixed,trace,64,64);}
        catch(IllegalArgumentException expected){
            check(attempt(fixed,trace,new int[]{0,0},true)==null,"invalid trace admitted");
            cases++;denied++;return;
        }
        valid++;
        for(int flags=0;flags<4;flags++){
            var shapes=List.of(new Shape(16,8,(flags&1)!=0),new Shape(24,8,(flags&2)!=0));
            baseline=plan(shapes,trace,64,64);
            for(int a:MASKS)for(int b:MASKS){
                boolean expected=compatible(trace,0,a)&&compatible(trace,1,b);
                Plan actual=attempt(shapes,trace,new int[]{a,b},true);
                check((actual!=null)==expected,"cross-owner evidence mismatch");
                if(actual!=null){check(actual.equals(baseline),"placement differs from legacy");admitted++;}
                else denied++;
                cases++;
            }
            check(attempt(shapes,trace,new int[]{0,0},false)==null,"partial evidence admitted");
            cases++;denied++;
        }
    }
    private static void enumerate(ArrayList<Event> trace,int left){
        if(left==0){test(trace);return;}
        for(Event event:ALPHABET){trace.add(event);enumerate(trace,left-1);trace.remove(trace.size()-1);}
    }
    public static void main(String[] args){
        for(int n=0;n<=5;n++)enumerate(new ArrayList<>(),n);
        // Directed longer traces exercise two live loans and identity swaps.
        var shapes=List.of(new Shape(16,8,false),new Shape(24,8,false));
        var c0=new Event(Kind.CREATE,0,-1);var c1=new Event(Kind.CREATE,1,-1);
        var b0=new Event(Kind.BORROW,0,0);var b1=new Event(Kind.BORROW,1,1);
        var r0=new Event(Kind.RELEASE,0,0);var r1=new Event(Kind.RELEASE,1,1);
        var d0=new Event(Kind.DROP,0,-1);var e1=new Event(Kind.ESCAPE,1,-1);
        var suspend=new Event(Kind.SUSPEND,-1,-1);
        var good=List.of(c0,c1,b0,b1,r0,r1,d0,suspend,e1);
        check(attempt(shapes,good,new int[]{0,5},true)!=null,"valid separate evidence denied");
        check(attempt(shapes,good,new int[]{4,1},true)==null,"borrowed suspension evidence");
        check(attempt(shapes,good,new int[]{1,4},true)==null,"borrowed escape evidence");
        check(attempt(shapes,List.of(c0,c1,b0,b1,new Event(Kind.RELEASE,0,1),r1,d0,e1),new int[]{0,1},true)==null,"cross-owner loan release");
        check(attempt(shapes,List.of(c0,c1,b0,b1,suspend,r0,r1,d0,e1),new int[]{4,5},true)==null,"live loans crossed suspension");
        check(traces==402234&&valid>0&&admitted>0&&denied>0&&cases==admitted+denied,"inventory/nonvacuity");
        System.out.printf("AGGREGATE_MULTI_OWNER_ESCAPE_PASS traces=%d valid=%d cases=%d admitted=%d denied=%d directed=5%n",traces,valid,cases,admitted,denied);
    }
}
