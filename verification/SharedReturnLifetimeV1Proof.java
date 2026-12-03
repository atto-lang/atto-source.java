import dev.atto.compiler.lifetime.SharedReturnLifetimeV1;
import dev.atto.compiler.lifetime.SharedReturnLifetimeV1.Status;
import java.util.Arrays;
import java.util.ArrayList;

public final class SharedReturnLifetimeV1Proof {
    static boolean bit(int a,int i){return (a&(1<<i))!=0;}
    static void require(boolean x){if(!x)throw new AssertionError("independent oracle mismatch");}
    public static void main(String[] args){
        int[][] pairs={{0,1},{0,2},{1,0},{1,2},{2,0},{2,1}};
        int[][] originSets={{0},{1},{0,1}};
        long cases=0,accepted=0,infeasible=0,unproven=0,coincident=0;
        for(int graph=0;graph<64;graph++){
            var es=new ArrayList<int[]>();
            for(int i=0;i<6;i++)if((graph&(1<<i))!=0)es.add(pairs[i]);
            int[][] edges=es.toArray(int[][]::new);
            var candidates=new ArrayList<Integer>();
            for(int v=0;v<8;v++){
                boolean ok=true;
                for(int[] e:edges)ok &= !bit(v,e[1])||bit(v,e[0]);
                if(ok)candidates.add(v);
            }
            for(int a=0;a<3;a++)for(int b=0;b<3;b++)for(int result=0;result<3;result++){
                int[] inputs={a,b};
                for(int[] origins:originSets){
                    boolean universal=true;
                    for(int slot:origins)for(int v:candidates)
                        universal &= !bit(v,result)||bit(v,inputs[slot]);
                    for(int points=1;points<=2;points++){
                        int range=1<<points, lowers=points==1?range:1;
                        for(int u=0;u<range;u++)for(int w=0;w<range;w++)for(int uses=0;uses<range;uses++)
                        for(int r=0;r<lowers;r++)for(int s=0;s<lowers;s++){
                            long[] lower={r,s},upper={u,w};
                            var actual=SharedReturnLifetimeV1.instantiate(points,3,inputs,result,origins,edges,lower,upper,uses);
                            cases++;
                            if(!universal){
                                unproven++;if(u==w&&r==s)coincident++;
                                require(actual.status()==Status.UNPROVEN_ORIGIN && actual.originSlots()==0 && actual.regions().length==0);
                                continue;
                            }
                            long[] expected=new long[3];boolean feasible=true;
                            for(int point=0;point<points;point++){
                                long m=1L<<point;int intersection=7;boolean any=false;
                                for(int v:candidates){
                                    boolean ok=(uses&m)==0||bit(v,result);
                                    for(int slot=0;slot<2;slot++){
                                        boolean live=bit(v,inputs[slot]);
                                        ok &= ((lower[slot]&m)==0||live)&&(!live||(upper[slot]&m)!=0);
                                    }
                                    if(ok){any=true;intersection &= v;}
                                }
                                if(!any){feasible=false;break;}
                                for(int i=0;i<3;i++)if(bit(intersection,i))expected[i]|=m;
                            }
                            if(!feasible){
                                infeasible++;
                                require(actual.status()==Status.INFEASIBLE && actual.originSlots()==0 && actual.regions().length==0);
                            }else{
                                accepted++;long slots=0;for(int slot:origins)slots|=1L<<slot;
                                require(actual.status()==Status.ACCEPTED&&actual.originSlots()==slots&&Arrays.equals(actual.regions(),expected));
                            }
                        }
                    }
                }
            }
        }
        require(cases==497664&&accepted==139320&&infeasible==215496&&unproven==142848&&coincident==35712);
        var high=SharedReturnLifetimeV1.instantiate(64,2,new int[]{0},1,new int[]{0},new int[][]{{0,1}},new long[]{Long.MIN_VALUE},new long[]{Long.MIN_VALUE},Long.MIN_VALUE);
        require(high.status()==Status.ACCEPTED&&Arrays.equals(high.regions(),new long[]{Long.MIN_VALUE,Long.MIN_VALUE}));
        high.regions()[0]=0;require(high.regions()[0]==Long.MIN_VALUE);
        int malformed=0;
        try{SharedReturnLifetimeV1.instantiate(1,1,new int[]{0,0},0,new int[]{1,1},new int[0][2],new long[]{0,0},new long[]{1,1},1);}catch(IllegalArgumentException e){malformed++;}
        try{SharedReturnLifetimeV1.instantiate(1,1,new int[]{0},0,new int[0],new int[0][2],new long[]{0},new long[]{1},1);}catch(IllegalArgumentException e){malformed++;}
        try{SharedReturnLifetimeV1.instantiate(1,1,new int[]{0},0,new int[]{0},new int[0][2],new long[]{0},new long[]{1},2);}catch(IllegalArgumentException e){malformed++;}
        require(malformed==3);
        System.out.println("shared-return cases="+cases+" accepted="+accepted+" infeasible="+infeasible+" unproven="+unproven+" coincident-mask-denials="+coincident);
    }
}
