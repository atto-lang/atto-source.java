package dev.oreslang.compiler.sql;

import java.util.ArrayDeque;
import java.util.HashSet;

/** Exhaustive finite single-credit abstraction; independent of runtime scheduling. */
public final class SqlAsyncReadGateModel {
    enum Phase { IDLE, RUNNING, CANCELLED, READY, DRAINED, FAILED }
    enum Action { SUBMIT, CANCEL, FINISH_OK, FINISH_FAIL, POLL, FORGED_POLL, FORGED_CANCEL, RETIRE }
    enum Outcome { DENIED, SUBMITTED, CANCELLED, FINISHED, READY, DRAINED, FAILED, RETIRED }
    record State(int serial, Phase phase, boolean retired) { }
    record Edge(State state, Outcome outcome) { }
    record Counts(int states, int transitions, int assertions) { }
    static Edge denied(State s) { return new Edge(s,Outcome.DENIED); }
    static Edge step(State s, Action a, String mutant) {
        int n=s.serial(); Phase p=s.phase(); boolean retired=s.retired();
        if(a==Action.FORGED_POLL || a==Action.FORGED_CANCEL) {
            if(!mutant.equals("value-ticket"))return denied(s);
            a=a==Action.FORGED_POLL?Action.POLL:Action.CANCEL;
        }
        return switch(a) {
            case SUBMIT -> p==Phase.IDLE && (!retired || mutant.equals("reuse-retired")) && n<3
                ?new Edge(new State(n+1,Phase.RUNNING,retired),Outcome.SUBMITTED):denied(s);
            case CANCEL -> p==Phase.RUNNING?new Edge(new State(n,mutant.equals("early-release")?Phase.IDLE:Phase.CANCELLED,retired),Outcome.CANCELLED):denied(s);
            case FINISH_OK -> p==Phase.RUNNING||p==Phase.CANCELLED?new Edge(new State(n,p==Phase.CANCELLED&&!mutant.equals("publish-cancelled")?Phase.DRAINED:Phase.READY,retired),Outcome.FINISHED):denied(s);
            case FINISH_FAIL -> p==Phase.RUNNING||p==Phase.CANCELLED?new Edge(new State(n,p==Phase.CANCELLED?Phase.DRAINED:Phase.FAILED,!mutant.equals("failure-live")),Outcome.FINISHED):denied(s);
            case POLL -> switch(p) {
                case READY -> new Edge(new State(n,mutant.equals("duplicate")?Phase.READY:Phase.IDLE,retired),Outcome.READY);
                case DRAINED -> new Edge(new State(n,Phase.IDLE,retired),Outcome.DRAINED);
                case FAILED -> new Edge(new State(n,Phase.IDLE,retired),Outcome.FAILED);
                default -> denied(s);
            };
            case RETIRE -> p==Phase.IDLE?new Edge(new State(n,p,true),Outcome.RETIRED):denied(s);
            default -> denied(s);
        };
    }
    static void require(boolean c,String message) { if(!c)throw new AssertionError(message); }
    static Counts explore(String mutant) {
        var initial=new State(0,Phase.IDLE,false);var queue=new ArrayDeque<State>();var seen=new HashSet<State>();
        queue.add(initial);seen.add(initial);int edges=0,assertions=0;
        while(!queue.isEmpty()) {
            var s=queue.remove();
            for(var a:Action.values()) {
                var e=step(s,a,mutant);var t=e.state();var o=e.outcome();edges++;
                require(t.serial()>=s.serial()&&t.serial()<=3,"serial domain");
                require(!s.retired()||t.retired(),"terminal retirement");
                require(o!=Outcome.SUBMITTED||(!s.retired()&&s.phase()==Phase.IDLE&&t.serial()==s.serial()+1),"credit or retired reuse");
                require((a!=Action.FORGED_POLL&&a!=Action.FORGED_CANCEL)||(o==Outcome.DENIED&&s.equals(t)),"forged ticket");
                require(o!=Outcome.CANCELLED||t.phase()==Phase.CANCELLED,"premature credit release");
                require(!(a==Action.FINISH_OK&&s.phase()==Phase.CANCELLED)||t.phase()==Phase.DRAINED,"cancelled publication");
                require(!(a==Action.FINISH_FAIL&&o==Outcome.FINISHED)||t.retired(),"failure not terminal");
                require(!(o==Outcome.READY||o==Outcome.DRAINED||o==Outcome.FAILED)||t.phase()==Phase.IDLE,"duplicate completion");
                require(o!=Outcome.DENIED||s.equals(t),"denial changed state");
                assertions+=9;if(seen.add(t))queue.add(t);
            }
        }
        return new Counts(seen.size(),edges,assertions);
    }
    public static void main(String[] args) {
        var result=explore("");int rejected=0;
        for(String mutant:new String[]{"value-ticket","reuse-retired","early-release","publish-cancelled","failure-live","duplicate"}) {
            boolean failed=false;try{explore(mutant);}catch(AssertionError expected){failed=true;}
            require(failed,"surviving mutant "+mutant);rejected++;
        }
        System.out.println("PASS finite async read model: "+result+", "+rejected+" mutants rejected");
    }
}
