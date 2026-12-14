package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Experimental admission of a complete linear aggregate lifetime trace.
 * No claim that source lowering produces complete traces; exceptional paths,
 * loops and branching are deliberately outside this interface.
 */
final class AggregateLifetimePlacement {
    private AggregateLifetimePlacement() {}
    static final int MAX_EVENTS=4096, MAX_LOANS=256;
    enum Kind { CREATE, READ, BORROW, RELEASE, DROP, ESCAPE, SUSPEND }
    enum Storage { STACK, CONTINUATION, ACTOR_HEAP }
    record Shape(int bytes,int alignment,boolean dynamic) {}
    // RELEASE names the original owner and exact loan ID. Unused loan=-1;
    // SUSPEND has owner=-1. ESCAPE is same-actor ownership transfer only.
    record Event(Kind kind,int owner,int loan) {}
    record Placement(int owner,Storage storage,AggregateStackLayout.Lifetime lifetime) {}
    record Plan(List<Placement> placements,AggregateStackLayout.Layout stack,
                AggregateStackLayout.Layout continuation) {
        Plan { placements=List.copyOf(placements); }
    }
    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("E_AGGREGATE_LIFETIME_PLACEMENT_V1: "+reason);
    }
    // Seven boundary bits match the index reference contract. This adapter
    // checks supplied evidence, not its completeness or source provenance.
    static final int RETURN=1, LONGER_STORE=2, SUSPENSION=4, ACTOR_TASK=8,
            FOREIGN_OPAQUE=16, UNKNOWN=32, DEFERRED=64;
    static Plan planWithEscapeFacts(List<Shape> input,List<Event> trace,int stackBudget,
                                    int continuationBudget,int[] masks,boolean complete) {
        if(input==null||masks==null||!complete||input.size()>AggregateStackLayout.MAX_VALUES
                ||masks.length!=input.size())throw deny("incomplete escape inventory");
        int[] snapshot=masks.clone();
        for(int m:snapshot)if((m&~127)!=0||(m&(ACTOR_TASK|FOREIGN_OPAQUE|UNKNOWN|DEFERRED))!=0)
            throw deny("unsupported escape boundary");
        return planInternal(input,trace,stackBudget,continuationBudget,snapshot);
    }
    static Plan plan(List<Shape> input,List<Event> trace,int stackBudget,int continuationBudget) {
        return planInternal(input,trace,stackBudget,continuationBudget,null);
    }
    private static Plan planInternal(List<Shape> input,List<Event> trace,int stackBudget,int continuationBudget,int[] masks) {
        if(input==null||trace==null)throw deny("null inventory");
        if(stackBudget<0||stackBudget>AggregateStackLayout.MAX_BYTES
                ||continuationBudget<0||continuationBudget>AggregateStackLayout.MAX_BYTES
                ||input.size()>AggregateStackLayout.MAX_VALUES||trace.size()>MAX_EVENTS)throw deny("inventory or budget");
        final List<Shape> shapes;
        final List<Event> events;
        try {
            shapes=List.copyOf(input);
            events=List.copyOf(trace);
        } catch(NullPointerException invalid) {
            throw deny("null inventory entry");
        }
        int n=shapes.size();
        if(n>AggregateStackLayout.MAX_VALUES||events.size()>MAX_EVENTS||(masks!=null&&masks.length!=n))throw deny("inventory");
        for(Shape s:shapes)if(s.bytes()<=0||s.bytes()>AggregateStackLayout.MAX_BYTES
                ||s.alignment()<=0||s.alignment()>AggregateStackLayout.MAX_ALIGNMENT
                ||Integer.bitCount(s.alignment())!=1)throw deny("shape");
        int[] begin=new int[n],end=new int[n],loans=new int[n],loanOwner=new int[MAX_LOANS];
        Arrays.fill(begin,-1);Arrays.fill(end,-1);Arrays.fill(loanOwner,-1);
        boolean[] loanIssued=new boolean[MAX_LOANS],crossed=new boolean[n],escaped=new boolean[n];
        for(int t=0;t<events.size();t++){
            Event e=events.get(t);
            if(e.kind()==null)throw deny("event kind");
            if(e.kind()==Kind.SUSPEND){
                if(e.owner()!=-1||e.loan()!=-1)throw deny("suspend fields");
                for(int i=0;i<n;i++)if(begin[i]>=0&&end[i]<0){
                    if(loans[i]!=0)throw deny("loan across suspension");
                    crossed[i]=true;
                }
                continue;
            }
            int i=e.owner(),l=e.loan();
            if(i<0||i>=n)throw deny("owner");
            boolean loanEvent=e.kind()==Kind.BORROW||e.kind()==Kind.RELEASE;
            if(loanEvent?(l<0||l>=MAX_LOANS):l!=-1)throw deny("loan fields");
            if(e.kind()==Kind.CREATE){
                if(begin[i]>=0)throw deny("duplicate create");
                begin[i]=t;continue;
            }
            if(begin[i]<0||end[i]>=0)throw deny("owner not live");
            switch(e.kind()){
                case READ -> {}
                case BORROW -> {
                    if(loanIssued[l])throw deny("duplicate loan identity");
                    loanIssued[l]=true;loanOwner[l]=i;loans[i]++;
                }
                case RELEASE -> {
                    if(loanOwner[l]!=i)throw deny("unmatched loan release");
                    loanOwner[l]=-1;loans[i]--;
                }
                case DROP,ESCAPE -> {
                    if(loans[i]!=0)throw deny("retirement with live loan");
                    end[i]=t+1;escaped[i]=e.kind()==Kind.ESCAPE;
                }
                default -> throw deny("event");
            }
        }
        var placements=new ArrayList<Placement>();
        var stack=new ArrayList<AggregateStackLayout.Lifetime>();
        var continuation=new ArrayList<AggregateStackLayout.Lifetime>();
        for(int i=0;i<n;i++){
            if(begin[i]<0||end[i]<0||loans[i]!=0)throw deny("incomplete lifetime");
            if(masks!=null){
                int m=masks[i];
                if((m&(RETURN|LONGER_STORE))!=0&&!escaped[i])throw deny("escape facts contradict terminal event");
                if((m&SUSPENSION)!=0&&!crossed[i])throw deny("escape facts contradict suspension trace");
            }
            Shape s=shapes.get(i);
            Storage storage=s.dynamic()||escaped[i]?Storage.ACTOR_HEAP:crossed[i]?Storage.CONTINUATION:Storage.STACK;
            var life=new AggregateStackLayout.Lifetime(begin[i],end[i],s.bytes(),s.alignment());
            placements.add(new Placement(i,storage,life));
            if(storage==Storage.STACK)stack.add(life);
            if(storage==Storage.CONTINUATION)continuation.add(life);
        }
        return new Plan(placements,AggregateStackLayout.plan(stack,stackBudget),
                AggregateStackLayout.plan(continuation,continuationBudget));
    }
}
