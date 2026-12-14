package dev.oreslang.types;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.types.BorrowMirAuditV1.*;
public final class BorrowMirShadowReplayV1Smoke {
    static Instruction event(long id, String op, int owner, boolean copy) { return new Instruction(id,id,op,owner,copy,false); }
    static Report report(List<Instruction> events) { return new Report(CONTRACT_VERSION,false,false,List.of(new FunctionTrace("echo",1,MODEL_ONLY,"restricted",events))); }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int passed=0;
        for(int n=1;n<=64;n++) for(int root=1;root<=n;root++) {
            var events=new ArrayList<Instruction>();
            for(int i=1;i<=n;i++)events.add(event(i,"INIT",i,true));
            events.add(event(n+1,"READ",root,true)); events.add(event(n+2,"RETURN",0,false));
            var result=BorrowMirShadowReplayV1.replay(report(events));
            check(result.modeled()==1 && result.unavailable()==0 && result.events()==n+2);passed++;
        }
        var init=event(1,"INIT",1,true);var read=event(2,"READ",1,true);var ret=event(3,"RETURN",0,false);
        var bad=List.of(List.of(init,ret),List.of(init,read),List.of(init,read,ret,event(4,"READ",1,true)),
            List.of(init,event(2,"READ",2,true),ret),List.of(init,event(2,"INIT",1,true),ret),
            List.of(init,new Instruction(2,3,"READ",1,true,false),ret),List.of(init,new Instruction(2,2,"READ",1,true,true),ret),
            List.of(event(1,"INIT",1,false),read,ret),List.of(init,read,event(3,"RETURN",1,false)),List.of(init,read,event(3,"RETURN",0,true)),
            List.of(init,event(2,"MOVE",1,true),ret),List.of(init,read,event(3,"READ",1,true),event(4,"RETURN",0,false)));
        for(var v:bad){boolean rejected=false;try{BorrowMirShadowReplayV1.replay(report(v));}catch(IllegalArgumentException e){rejected=true;}check(rejected);}
        System.out.println("JAVA_SHADOW_REPLAY_PASS accepted="+passed+" rejected="+bad.size()+" MODEL_ONLY");
    }
}
