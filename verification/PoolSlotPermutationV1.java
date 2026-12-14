import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.util.Arrays;
public final class PoolSlotPermutationV1 {
 static void require(boolean v){if(!v)throw new AssertionError("pool slot history mismatch");}
 static long[] snap(MultiPoolReservationLedgerV1 l){long[] x=new long[3];require(l.snapshot_into(x));return x;}
 static void equal(long[] a,long[] b){require(Arrays.equals(a,b));}
 public static void main(String[] args){
  int cases=0,denied=0,stale=0,foreignCount=0;
  int[][] orders={{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
  for(int slots=1;slots<=3;slots++)for(int[] order:orders)for(int mask=0;mask<64;mask++){
   var l=new MultiPoolReservationLedgerV1(new long[]{2,2,2},slots);
   var foreign=new MultiPoolReservationLedgerV1(new long[]{2,2,2},slots);
   long[] handles=new long[3],expected=new long[3];int occupied=0;
   for(int i:order){
    long amount=(mask>>(2*i))&3;boolean[] select=new boolean[3];long[] req=new long[3];select[i]=true;req[i]=amount;
    boolean fit=amount<=2&&occupied<slots;handles[i]=l.reserve(select,req);require((handles[i]!=0)==fit);
    if(fit){occupied++;expected[i]=amount;require(!foreign.acknowledge_reclaim(handles[i]));foreignCount++;}else denied++;
    equal(snap(l),expected);equal(snap(foreign),new long[3]);
   }
   for(int j=2;j>=0;j--){int i=order[j];if(handles[i]!=0){require(l.acknowledge_reclaim(handles[i]));expected[i]=0;equal(snap(l),expected);}}
   long next=l.reserve(new boolean[]{true,true,true},new long[]{2,2,2});require(next!=0);
   for(long old:handles)if(old!=0){require(!l.acknowledge_reclaim(old));stale++;equal(snap(l),new long[]{2,2,2});}
   require(l.acknowledge_reclaim(next));equal(snap(l),new long[3]);cases++;
  }
  require(cases==1152&&denied>0&&stale>0&&foreignCount==stale);
  System.out.println("POOL_SLOT_PERMUTATION_PASS cases="+cases+" denied="+denied+" stale="+stale+" foreign="+foreignCount);
 }
}
