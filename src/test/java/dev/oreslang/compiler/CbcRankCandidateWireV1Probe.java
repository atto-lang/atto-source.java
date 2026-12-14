package dev.oreslang.compiler;
import java.util.Arrays;
import static dev.oreslang.compiler.CbcRankCandidateWireV1.*;
public final class CbcRankCandidateWireV1Probe {
    static final Identity ID=new Identity("a".repeat(64),"b".repeat(64),"c".repeat(64),"d".repeat(64));
    static void need(boolean b){if(!b)throw new AssertionError();}
    static void denied(Runnable r){try{r.run();throw new AssertionError("accepted invalid wire");}catch(IllegalArgumentException expected){}}
    public static void main(String[] args){
        int cases=0;
        for(int n=0;n<=5;n++){
            int combinations=1;for(int i=0;i<n;i++)combinations*=n+1;
            for(int k=0;k<combinations;k++){
                int[] a=new int[n];int v=k;for(int i=0;i<n;i++){a[i]=v%(n+1)-1;v/=n+1;}
                byte[] w=encode(ID,a);need(Arrays.equals(a,decode(w,ID,n)));cases++;
            }
        }
        byte[] wire=encode(ID,new int[]{-1,1,0});
        int negatives=0;
        for(int i=0;i<140;i++)for(int bit=0;bit<8;bit++){
            byte[] changed=wire.clone();changed[i]^=(byte)(1<<bit);denied(()->decode(changed,ID,3));negatives++;
        }
        for(int n=0;n<wire.length;n++){byte[] shortWire=Arrays.copyOf(wire,n);denied(()->decode(shortWire,ID,3));negatives++;}
        denied(()->decode(Arrays.copyOf(wire,wire.length+1),ID,3));negatives++;
        denied(()->decode(wire,ID,4));negatives++;
        denied(()->decode(wire,new Identity(ID.mir(),ID.source(),ID.compiler(),"e".repeat(64)),3));negatives++;
        denied(()->encode(ID,new int[]{-2}));negatives++;
        denied(()->encode(ID,new int[]{1}));negatives++;
        denied(()->encode(ID,new int[MAX_NODES+1]));negatives++;
        denied(()->new Identity("A".repeat(64),ID.source(),ID.compiler(),ID.configuration()));negatives++;
        int[] max=new int[MAX_NODES];Arrays.fill(max,MAX_NODES-1);need(Arrays.equals(max,decode(encode(ID,max),ID,MAX_NODES)));
        int[] decoded=decode(wire,ID,3);decoded[0]=0;need(decode(wire,ID,3)[0]==-1);
        System.out.printf("CBC_RANK_WIRE_PASS roundtrips=%d negative=%d max_nodes=%d bytes=%d%n",cases,negatives,MAX_NODES,encode(ID,max).length);
    }
}
