package dev.oreslang.compiler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Bounded verifier of explicit CFG lifetime events; not source extraction or physical layout. */
final class AggregateCfgLifetimeAdmission {
    private AggregateCfgLifetimeAdmission() {}
    static final int MAX_OWNERS=8, MAX_NODES=256, MAX_EDGES=1024, MAX_STATES=32768;
    enum Op { NOP, CREATE, READ, BORROW, RELEASE, DROP, ESCAPE, SUSPEND }
    enum Exit { NONE, NORMAL, EXCEPTIONAL }
    enum Storage { UNUSED, STACK, CONTINUATION, ACTOR_HEAP }
    record Node(Op op,int owner,int loan,Exit exit,List<Integer> successors) {}
    record Plan(List<Storage> storage,int reachableStates) {
        Plan { storage=List.copyOf(storage); }
    }
    private record Work(int node,int state) {}
    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("E_AGGREGATE_CFG_LIFETIME_V1: "+reason);
    }
    private static int phase(int state,int owner){return (state >>> (3*owner)) & 7;}
    private static int set(int state,int owner,int value){int shift=3*owner;return (state & ~(7<<shift)) | (value<<shift);}
    private static boolean live(int phase){return phase>=1&&phase<=3;}
    private static void promote(Storage[] storage,int owner,Storage value){
        if(storage[owner].ordinal()<value.ordinal())storage[owner]=value;
    }
    static Plan verify(List<Boolean> dynamicInput,List<Node> input,boolean complete){
        if(!complete||dynamicInput==null||input==null||dynamicInput.size()>MAX_OWNERS
                ||input.isEmpty()||input.size()>MAX_NODES)throw deny("incomplete or oversized CFG");
        final List<Boolean> dynamic;
        final List<Node> original;
        try{dynamic=List.copyOf(dynamicInput);original=List.copyOf(input);}
        catch(NullPointerException ex){throw deny("null inventory entry");}
        if(dynamic.size()>MAX_OWNERS||original.isEmpty()||original.size()>MAX_NODES)throw deny("inventory");
        int n=original.size(), owners=dynamic.size(), edgeCount=0;
        var nodes=new ArrayList<Node>(n);
        for(Node x:original){
            if(x.op()==null||x.exit()==null||x.successors()==null)throw deny("null node field");
            if(x.successors().size()>MAX_EDGES-edgeCount)throw deny("edge budget");
            final List<Integer> edges;
            try{edges=List.copyOf(x.successors());}catch(NullPointerException ex){throw deny("null successor");}
            if(edges.size()>MAX_EDGES-edgeCount)throw deny("edge budget");
            edgeCount+=edges.size();
            if((x.exit()!=Exit.NONE)!=edges.isEmpty())throw deny("exit shape");
            if(new HashSet<>(edges).size()!=edges.size())throw deny("duplicate edge");
            for(int e:edges)if(e<0||e>=n)throw deny("edge target");
            if(x.op()==Op.NOP||x.op()==Op.SUSPEND){
                if(x.owner()!=-1||x.loan()!=-1)throw deny("event fields");
            }else{
                if(x.owner()<0||x.owner()>=owners)throw deny("owner identity");
                // This profile has one non-reusable loan identity per owner.
                if(x.loan()!=((x.op()==Op.BORROW||x.op()==Op.RELEASE)?x.owner():-1))throw deny("loan identity");
            }
            nodes.add(new Node(x.op(),x.owner(),x.loan(),x.exit(),edges));
        }
        Storage[] storage=new Storage[owners];java.util.Arrays.fill(storage,Storage.UNUSED);
        var seen=new HashSet<Work>();var queue=new ArrayDeque<Work>();
        Work start=new Work(0,0);seen.add(start);queue.add(start);
        boolean[] reached=new boolean[n];boolean exitReached=false;
        while(!queue.isEmpty()){
            Work w=queue.remove();Node x=nodes.get(w.node());int state=w.state();reached[w.node()]=true;
            int i=x.owner(),p=i<0?0:phase(state,i);
            switch(x.op()){
                case NOP -> {}
                case CREATE -> {if(p!=0)throw deny("duplicate create");state=set(state,i,1);promote(storage,i,dynamic.get(i)?Storage.ACTOR_HEAP:Storage.STACK);}
                case READ -> {if(!live(p))throw deny("read outside lifetime");}
                case BORROW -> {if(p!=1)throw deny("invalid or reused loan");state=set(state,i,2);}
                case RELEASE -> {if(p!=2)throw deny("unmatched release");state=set(state,i,3);}
                case DROP,ESCAPE -> {if(!live(p)||p==2)throw deny("invalid retirement");state=set(state,i,4);if(x.op()==Op.ESCAPE)promote(storage,i,Storage.ACTOR_HEAP);}
                case SUSPEND -> {for(int j=0;j<owners;j++){int q=phase(state,j);if(q==2)throw deny("loan across suspension");if(live(q))promote(storage,j,Storage.CONTINUATION);}}
            }
            if(x.exit()!=Exit.NONE){
                for(int j=0;j<owners;j++)if(live(phase(state,j)))throw deny("live owner at exit");
                exitReached=true;
            }
            for(int target:x.successors()){
                Work next=new Work(target,state);
                if(!seen.contains(next)){
                    if(seen.size()>=MAX_STATES)throw deny("state budget");
                    seen.add(next);queue.add(next);
                }
            }
        }
        if(!exitReached)throw deny("no reachable exit");
        for(boolean r:reached)if(!r)throw deny("unreachable node");
        return new Plan(List.of(storage),seen.size());
    }
}
