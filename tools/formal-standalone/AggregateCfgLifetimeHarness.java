package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

/** Independent recursive product exploration using explicit per-owner state records. */
final class AggregateCfgLifetimeHarness {
    record Owner(boolean created,boolean retired,int loan) {}
    record At(int node,Owner a,Owner b) {}
    static final Owner ABSENT=new Owner(false,false,0);
    static final Op[] OPS={Op.NOP,Op.READ,Op.BORROW,Op.RELEASE,Op.DROP,Op.ESCAPE,Op.SUSPEND};
    static void check(boolean ok){if(!ok)throw new AssertionError("CFG reference mismatch");}
    static boolean live(Owner o){return o.created()&&!o.retired();}
    static Node node(Op op,int owner,Exit exit,Integer... edges){return new Node(op,owner,op==Op.BORROW||op==Op.RELEASE?owner:-1,exit,List.of(edges));}
    static Node token(int id,Exit exit,List<Integer> edges){
        Op op=id==0?Op.NOP:id==11?Op.SUSPEND:OPS[1+(id-1)%5];
        int owner=id==0||id==11?-1:(id-1)/5;
        if(op==Op.SUSPEND)owner=-1;
        return new Node(op,owner,op==Op.BORROW||op==Op.RELEASE?owner:-1,exit,edges);
    }
    static final class Oracle {
        final List<Node> nodes;final boolean[] dynamic;final int[] rank={0,0};
        final HashSet<At> seen=new HashSet<>();final HashSet<Integer> reached=new HashSet<>();boolean exit;
        Oracle(List<Node> nodes,boolean[] dynamic){this.nodes=nodes;this.dynamic=dynamic;}
        void walk(int v,Owner a,Owner b){
            if(!seen.add(new At(v,a,b)))return;reached.add(v);Node x=nodes.get(v);
            Owner[] os={a,b};int i=x.owner();
            if(x.op()==Op.SUSPEND){for(int j=0;j<2;j++){if(os[j].loan()==1)throw new IllegalStateException();if(live(os[j]))rank[j]=Math.max(rank[j],2);}}
            else if(x.op()!=Op.NOP){
                Owner o=os[i];
                os[i]=switch(x.op()){
                    case CREATE -> {if(o.created())throw new IllegalStateException();rank[i]=Math.max(rank[i],dynamic[i]?3:1);yield new Owner(true,false,0);}
                    case READ -> {if(!live(o))throw new IllegalStateException();yield o;}
                    case BORROW -> {if(!live(o)||o.loan()!=0)throw new IllegalStateException();yield new Owner(true,false,1);}
                    case RELEASE -> {if(!live(o)||o.loan()!=1)throw new IllegalStateException();yield new Owner(true,false,2);}
                    case DROP,ESCAPE -> {if(!live(o)||o.loan()==1)throw new IllegalStateException();if(x.op()==Op.ESCAPE)rank[i]=3;yield new Owner(true,true,0);}
                    default -> throw new AssertionError();
                };
            }
            if(x.exit()!=Exit.NONE){if(live(os[0])||live(os[1]))throw new IllegalStateException();exit=true;}
            for(int next:x.successors())walk(next,os[0],os[1]);
        }
        List<Storage> result(){try{walk(0,ABSENT,ABSENT);if(!exit||reached.size()!=nodes.size())return null;return List.of(Storage.values()[rank[0]],Storage.values()[rank[1]]);}catch(IllegalStateException ex){return null;}}
    }
    static List<Storage> actual(List<Node> nodes,boolean a,boolean b){try{return verify(List.of(a,b),nodes,true).storage();}catch(IllegalArgumentException ex){check(ex.getMessage().startsWith("E_AGGREGATE_CFG_LIFETIME_V1:"));return null;}}
    static void deny(List<Node> nodes){check(actual(nodes,false,false)==null);}
    public static void main(String[] args){
        long cases=0,accepted=0,denied=0;
        // Two variable event vertices, each has a mandatory cleanup edge or branch to the other.
        // Self-loops and backedges are independently selectable. Both normal/exceptional cleanup paths exist.
        for(int mask=0;mask<16;mask++)for(int a=0;a<12;a++)for(int b=0;b<12;b++)for(int flags=0;flags<4;flags++)for(int cleanup=0;cleanup<4;cleanup++){
            var left=new ArrayList<Integer>(List.of(4));var right=new ArrayList<Integer>(List.of(6));
            if((mask&1)!=0)left.add(2);if((mask&2)!=0)left.add(3);if((mask&4)!=0)right.add(2);if((mask&8)!=0)right.add(3);
            var g=List.of(node(Op.CREATE,0,Exit.NONE,1),node(Op.CREATE,1,Exit.NONE,2,3),token(a,Exit.NONE,left),token(b,Exit.NONE,right),
                node((cleanup&1)==0?Op.DROP:Op.NOP,(cleanup&1)==0?0:-1,Exit.NONE,5),node(Op.DROP,1,Exit.NORMAL),
                node(Op.DROP,0,Exit.NONE,7),node((cleanup&2)==0?Op.DROP:Op.NOP,(cleanup&2)==0?1:-1,Exit.EXCEPTIONAL));
            boolean da=(flags&1)!=0,db=(flags&2)!=0;var want=new Oracle(g,new boolean[]{da,db}).result();var got=actual(g,da,db);
            check(java.util.Objects.equals(want,got));cases++;if(got==null)denied++;else accepted++;
        }
        // Loop may run indefinitely, but any finite exit must retire each live owner.
        var safe=List.of(node(Op.CREATE,0,Exit.NONE,1),node(Op.SUSPEND,-1,Exit.NONE,1,2),node(Op.DROP,0,Exit.NORMAL));
        check(actual(safe,false,false).equals(List.of(Storage.CONTINUATION,Storage.UNUSED)));
        deny(List.of(node(Op.CREATE,0,Exit.NONE,1),node(Op.BORROW,0,Exit.NONE,2),node(Op.SUSPEND,-1,Exit.NONE,2,3),node(Op.RELEASE,0,Exit.NONE,4),node(Op.DROP,0,Exit.EXCEPTIONAL)));
        deny(List.of(node(Op.CREATE,0,Exit.NONE,1),node(Op.NOP,-1,Exit.NONE,1,2),node(Op.NOP,-1,Exit.EXCEPTIONAL)));
        deny(List.of(node(Op.CREATE,0,Exit.NONE,0,1),node(Op.DROP,0,Exit.NORMAL)));
        deny(List.of(node(Op.NOP,-1,Exit.NONE,0)));
        deny(List.of(node(Op.NOP,-1,Exit.NORMAL),node(Op.NOP,-1,Exit.NORMAL)));
        deny(List.of(node(Op.CREATE,0,Exit.NONE,1),new Node(Op.BORROW,0,1,Exit.NONE,List.of(2)),node(Op.DROP,0,Exit.NORMAL)));
        var branch=List.of(node(Op.CREATE,0,Exit.NONE,1,2),node(Op.DROP,0,Exit.NORMAL),node(Op.ESCAPE,0,Exit.EXCEPTIONAL));
        check(actual(branch,false,false).equals(List.of(Storage.ACTOR_HEAP,Storage.UNUSED)));
        // Same join vertex with a different incoming loan state must be rechecked.
        deny(List.of(node(Op.CREATE,0,Exit.NONE,1,2),node(Op.NOP,-1,Exit.NONE,3),node(Op.BORROW,0,Exit.NONE,3),node(Op.DROP,0,Exit.NORMAL)));
        var conditional=List.of(node(Op.NOP,-1,Exit.NONE,1,3),node(Op.CREATE,0,Exit.NONE,2),node(Op.DROP,0,Exit.NONE,3),node(Op.NOP,-1,Exit.NORMAL));
        check(actual(conditional,false,false).equals(List.of(Storage.STACK,Storage.UNUSED)));
        var separate=List.of(node(Op.CREATE,0,Exit.NONE,1),node(Op.CREATE,1,Exit.NONE,2),node(Op.DROP,0,Exit.NONE,3),node(Op.SUSPEND,-1,Exit.NONE,3,4),node(Op.DROP,1,Exit.EXCEPTIONAL));
        check(actual(separate,false,false).equals(List.of(Storage.STACK,Storage.CONTINUATION)));
        check(actual(separate,true,false).equals(List.of(Storage.ACTOR_HEAP,Storage.CONTINUATION)));
        deny(List.of(node(Op.NOP,-1,Exit.NONE,1,1),node(Op.NOP,-1,Exit.NORMAL)));
        deny(List.of(node(Op.NOP,-1,Exit.NORMAL,0)));
        deny(List.of(node(Op.NOP,-1,Exit.NONE,1)));
        try{verify(List.of(false),List.of(node(Op.NOP,-1,Exit.NORMAL)),false);throw new AssertionError("incomplete inventory");}catch(IllegalArgumentException expected){}
        check(cases==36864&&accepted>0&&denied>0);
        System.out.printf("AGGREGATE_CYCLIC_CFG_PASS cases=%d accepted=%d denied=%d directed=16%n",cases,accepted,denied);
    }
}
