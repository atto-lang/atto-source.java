package dev.oreslang.types;
import java.util.*;
import static dev.oreslang.types.TemporalIdentityPlanV2.*;
import static dev.oreslang.types.TemporalIdentityPlanV2.Op.*;
public final class TemporalIdentityPlanV2Probe {
    static Edge e(int to,boolean ex){return new Edge(to,ex);}
    static Edge e(int to){return e(to,false);}
    static Node n(Op op,int id,Edge... es){return new Node(op,id,es);}
    static void check(boolean b){if(!b)throw new AssertionError();}
    static void deny(Runnable r){try{r.run();throw new AssertionError("accepted");}catch(IllegalArgumentException expected){}}
    static void controls(){
        var a=plan(2,new Node[]{n(ACQUIRE_W,0,e(1)),n(ACQUIRE_R,1,e(2)),n(RELEASE,0,e(3)),n(READ,1,e(4)),n(WRITE,0)});
        check(a[3].omit()&&!a[4].omit());
        var b=plan(2,new Node[]{n(ACQUIRE_W,0,e(1),e(2,true)),n(READ,0,e(3)),n(PURE,-1,e(3)),n(WRITE,0)});
        check(b[1].omit()&&!b[3].omit());
        var c=plan(2,new Node[]{n(ACQUIRE_W,0,e(1)),n(READ,0,e(2),e(2,true)),n(READ,0,e(1))});
        check(c[1].omit()&&!c[2].omit());
        var d=plan(2,new Node[]{n(ACQUIRE_W,0,e(1)),n(READ,0,e(2),e(2,true)),n(PURE,-1,e(1))});
        check(!d[1].omit()&&d[2].facts()==0);
        var w=plan(2,new Node[]{n(ACQUIRE_W,0,e(1)),n(WRITE,0,e(2),e(2,true)),n(READ,0,e(1))});
        check(!w[1].omit()&&!w[2].omit());
        var hi=plan(8,new Node[]{n(ACQUIRE_W,7,e(1)),n(READ,7),n(WRITE,7)});
        check(hi[1].facts()==49152&&hi[1].omit()&&hi[2].facts()==-1&&!hi[2].omit());
        deny(()->plan(0,new Node[]{n(PURE,-1)}));deny(()->plan(9,new Node[]{n(PURE,-1)}));
        deny(()->plan(2,new Node[]{}));deny(()->plan(2,new Node[]{null}));deny(()->plan(2,new Node[]{n(READ,2)}));
        deny(()->plan(2,new Node[]{n(UNKNOWN,0)}));deny(()->plan(2,new Node[]{n(PURE,-1,e(1))}));
        deny(()->plan(2,new Node[]{n(PURE,-1,e(0),e(0))}));
    }
    static void oracle(){
        List<Node> labels=new ArrayList<>();
        for(Op op:Op.values())if(op.ordinal()<=RELEASE.ordinal()){labels.add(n(op,0));labels.add(n(op,1));}else labels.add(n(op,-1));
        long graphs=0,states=0,checks=0,omitted=0,retained=0,exceptionEdges=0;
        for(int bits=0;bits<256;bits++){
            Edge[][] edges=new Edge[2][];
            for(int i=0;i<2;i++){List<Edge> es=new ArrayList<>();for(int j=0;j<2;j++)for(int k=0;k<2;k++)if((bits&(1<<(4*i+2*j+k)))!=0)es.add(e(j,k==1));edges[i]=es.toArray(Edge[]::new);}
            for(Node a:labels)for(Node b:labels){
                Node[] nodes={n(a.op(),a.id(),edges[0]),n(b.op(),b.id(),edges[1])};Decision[] decisions=plan(2,nodes);graphs++;
                int[] q=new int[18];for(int i=0;i<9;i++)q[i]=i;int tail=9,seen=511;
                for(int k=0;k<tail;k++){
                    int v=q[k]/9,s=q[k]%9;Node x=nodes[v];int pow=x.id()==1?3:1,loan=(s/pow)%3;states++;
                    if(x.op()==READ||x.op()==WRITE){checks++;if(decisions[v].omit()){omitted++;check(x.op()==READ?loan>0:loan==2);}else retained++;}
                    int normal=switch(x.op()){
                        case READ -> loan==0?0:1<<s;case WRITE -> loan!=2?0:1<<s;
                        case ACQUIRE_R -> loan!=0?0:1<<(s+pow);case ACQUIRE_W -> loan!=0?0:1<<(s+2*pow);
                        case RELEASE -> 1<<(s-loan*pow);case UNKNOWN,SUSPEND -> 511;default -> 1<<s;};
                    for(Edge edge:edges[v]){int values=edge.exceptional()?511:normal;if(edge.exceptional())exceptionEdges++;
                        for(int z=0;z<9;z++)if((values&(1<<z))!=0){int dest=edge.to()*9+z;if((seen&(1<<dest))==0){seen|=1<<dest;q[tail++]=dest;}}}
                }
            }
        }
        check(graphs==50176&&states==768384&&checks==218880&&omitted==1344&&retained==217536&&exceptionEdges==779328);
        System.out.printf("TEMPORAL_IDENTITY_V2_PASS graphs=%d states=%d checks=%d omitted=%d retained=%d exceptionEdges=%d%n",graphs,states,checks,omitted,retained,exceptionEdges);
    }
    public static void main(String[] args){controls();oracle();}
}
