package dev.oreslang.compiler;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.AggregateLifetimePlacement.*;

final class AggregateLifetimePlacementHarness {
    static void check(boolean ok,String m){if(!ok)throw new AssertionError(m);}
    // Independent order predicate for the single-owner/single-loan trace.
    static Storage oracle(List<Event> trace,boolean dynamic){
        int create=-1,terminal=-1,borrow=-1,release=-1;
        boolean escape=false;
        for(int i=0;i<trace.size();i++)switch(trace.get(i).kind()){
            case CREATE -> {if(create>=0)return null;create=i;}
            case DROP,ESCAPE -> {if(terminal>=0)return null;terminal=i;escape=trace.get(i).kind()==Kind.ESCAPE;}
            case BORROW -> {if(borrow>=0)return null;borrow=i;}
            case RELEASE -> {if(release>=0)return null;release=i;}
            default -> {}
        }
        if(create<0||terminal<=create||(borrow<0)!=(release<0))return null;
        if(borrow>=0&&!(create<borrow&&borrow<release&&release<terminal))return null;
        boolean crossed=false;
        for(int i=0;i<trace.size();i++){
            Kind k=trace.get(i).kind();
            if(k==Kind.READ&&!(create<i&&i<terminal))return null;
            if(k==Kind.SUSPEND){
                if(borrow>=0&&borrow<i&&i<release)return null;
                crossed|=create<i&&i<terminal;
            }
        }
        return dynamic||escape?Storage.ACTOR_HEAP:crossed?Storage.CONTINUATION:Storage.STACK;
    }
    static Event event(Kind k){return new Event(k,k==Kind.SUSPEND?-1:0,k==Kind.BORROW||k==Kind.RELEASE?0:-1);}
    static void enumerate(List<Event> trace,int remaining,long[] count){
        if(remaining==0){
            for(boolean dynamic:new boolean[]{false,true}){
                Storage expected=oracle(trace,dynamic),actual=null;
                try{actual=plan(List.of(new Shape(24,8,dynamic)),trace,64,64).placements().get(0).storage();}
                catch(IllegalArgumentException ignored){}
                check(expected==actual,"trace "+trace+" expected "+expected+" got "+actual);
                count[0]++;count[actual==null?1:actual.ordinal()+2]++;
            }
            return;
        }
        for(Kind k:Kind.values()){trace.add(event(k));enumerate(trace,remaining-1,count);trace.remove(trace.size()-1);}
    }
    static void deny(Runnable fn){try{fn.run();throw new AssertionError("accepted invalid");}catch(IllegalArgumentException expected){}}
    static Event e(Kind k,int owner,int loan){return new Event(k,owner,loan);}
    public static void main(String[] args){
        long[] count=new long[5];
        for(int n=0;n<=6;n++)enumerate(new ArrayList<>(),n,count);
        var shapes=List.of(new Shape(32,16,false),new Shape(32,16,false));
        var trace=List.of(e(Kind.CREATE,0,-1),e(Kind.BORROW,0,1),e(Kind.RELEASE,0,1),e(Kind.DROP,0,-1),
                e(Kind.CREATE,1,-1),e(Kind.DROP,1,-1));
        var p=plan(shapes,trace,32,0);
        check(p.stack().bytes()==32&&p.stack().slots().get(0).offset()==p.stack().slots().get(1).offset(),"drop-gated reuse");
        deny(()->plan(shapes,List.of(e(Kind.CREATE,0,-1),e(Kind.CREATE,1,-1),e(Kind.BORROW,0,1),e(Kind.RELEASE,1,1),e(Kind.DROP,0,-1),e(Kind.DROP,1,-1)),64,64));
        deny(()->plan(shapes,List.of(e(Kind.CREATE,0,-1),e(Kind.BORROW,0,1),e(Kind.RELEASE,0,1),e(Kind.DROP,0,-1),e(Kind.CREATE,1,-1),e(Kind.BORROW,1,1),e(Kind.RELEASE,1,1),e(Kind.DROP,1,-1)),64,64));
        deny(()->plan(List.of(new Shape(32,16,false)),List.of(event(Kind.CREATE),event(Kind.SUSPEND),event(Kind.DROP)),64,0));
        deny(()->plan(List.of(new Shape(32,16,false)),List.of(event(Kind.CREATE),event(Kind.DROP)),0,64));
        // Forge's conservative sequential candidate needs 128 bytes for
        // overlapping 8-byte payloads aligned to 8 and 64. Java's logical
        // planner also charges final enclosing-storage alignment.
        var mixed=List.of(new Shape(8,8,false),new Shape(8,64,false));
        var overlap=List.of(e(Kind.CREATE,0,-1),e(Kind.CREATE,1,-1),
                e(Kind.DROP,0,-1),e(Kind.DROP,1,-1));
        deny(()->plan(mixed,overlap,72,0));
        deny(()->plan(mixed,overlap,127,0));
        var exact=plan(mixed,overlap,128,0).stack();
        check(exact.bytes()==128&&exact.alignment()==64
                &&exact.slots().get(0).offset()==0&&exact.slots().get(1).offset()==64,
                "mixed alignment exact overlap layout");
        // Disjoint lifetimes may reuse storage; a verified lifetime planner
        // is not required to choose Forge's conservative no-reuse layout.
        var disjoint=List.of(e(Kind.CREATE,0,-1),e(Kind.DROP,0,-1),
                e(Kind.CREATE,1,-1),e(Kind.DROP,1,-1));
        var reused=plan(mixed,disjoint,64,0).stack();
        check(reused.bytes()==64&&reused.slots().get(0).offset()==0
                &&reused.slots().get(1).offset()==0,"mixed alignment disjoint reuse");
        // Reverse order differs from Forge's rounded-slot policy: Java
        // places a second 8-byte payload after the first, then rounds the
        // enclosing object to 64. Physical frame parity is not claimed.
        var reversed=List.of(new Shape(8,64,false),new Shape(8,8,false));
        var reverse=plan(reversed,overlap,64,0).stack();
        check(reverse.bytes()==64&&reverse.slots().get(0).offset()==0
                &&reverse.slots().get(1).offset()==8,"reverse payload layout");
        deny(()->plan(reversed,overlap,63,0));
        System.out.printf("AGGREGATE_LIFETIME_PLACEMENT_PASS cases=%d rejected=%d stack=%d continuation=%d heap=%d negatives=7 mixed_alignment=6%n",count[0],count[1],count[2],count[3],count[4]);
    }
}
