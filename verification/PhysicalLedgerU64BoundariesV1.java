import java.math.BigInteger;
import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
public final class PhysicalLedgerU64BoundariesV1 {
 static void check(boolean ok){if(!ok)throw new AssertionError("boundary oracle");}
 static BigInteger wide(long n){return new BigInteger(Long.toUnsignedString(n));}
 public static void main(String[] args){
  long[] v={0,1,2,Long.MAX_VALUE,Long.MIN_VALUE,Long.MIN_VALUE+1,-2,-1};
  int cases=0,admit=0,deny=0;
  for(long cap:v)for(int a=1;a<v.length;a++)for(int b=1;b<v.length;b++)for(int order=0;order<2;order++){
   var l=new PhysicalReservationLedgerV1(cap,2);
   var receipts=new PhysicalReservationLedgerV1.Receipt[2];
   long[] sizes={v[a],v[b]};BigInteger used=BigInteger.ZERO;
   for(int i=0;i<2;i++){
    var n=wide(sizes[i]);boolean expected=used.add(n).compareTo(wide(cap))<=0;
    var r=l.reserve(sizes[i]);check((r!=null)==expected);
    if(r!=null){receipts[i]=r;used=used.add(n);admit++;}else deny++;
    check(wide(l.used()).equals(used));
   }
   for(int i:new int[]{order,1-order})if(receipts[i]!=null){
    check(l.acknowledgeReclaim(receipts[i]));used=used.subtract(wide(sizes[i]));
    check(!l.acknowledgeReclaim(receipts[i]));check(wide(l.used()).equals(used));
   }
   check(l.used()==0);cases++;
  }
  check(cases==784&&admit==622&&deny==946);
  System.out.println("LEDGER_U64_PASS cases=784 admits=622 denies=946");
 }
}
