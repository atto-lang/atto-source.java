import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import java.math.BigInteger;
import java.util.concurrent.*;
public final class PhysicalLedgerDualU64V1 {
 static void check(boolean b){if(!b)throw new AssertionError("dual ledger oracle");}
 static BigInteger u(long n){return new BigInteger(Long.toUnsignedString(n));}
 static void invalid(Runnable f){try{f.run();}catch(IllegalArgumentException e){return;}throw new AssertionError("invalid accepted");}
 static void usage(PhysicalReservationLedgerV1 l,BigInteger c,BigInteger p){var s=l.usage();check(u(s.charged()).equals(c)&&u(s.reserved()).equals(p));}
 public static void main(String[] args) throws Exception {
  long h=Long.MIN_VALUE,m=-1L;
  long[] v={0,1,2,h-1,h,h+1,m-1,m};
  long[][] pairs={{1,1},{1,2},{2,h-1},{h-1,h},{h,h},{h,h+1},{1,m},{m,m},{h-1,m-1}};
  int cases=0,admits=0,denies=0,physical=0,charged=0;
  for(long cap:v)for(long backing:v)for(long[] a:pairs)for(long[] b:pairs)for(int order=0;order<2;order++){
   var l=new PhysicalReservationLedgerV1(cap,backing,2);var peer=new PhysicalReservationLedgerV1(cap,backing,2);
   var objects=new PhysicalReservationLedgerV1.Receipt[2];long[] tickets=new long[2];long[][] sizes={a,b};
   BigInteger c=BigInteger.ZERO,p=BigInteger.ZERO;
   for(int i=0;i<2;i++){
    long x=sizes[i][0],y=sizes[i][1];boolean chargeOk=c.add(u(x)).compareTo(u(cap))<=0,physicalOk=p.add(u(y)).compareTo(u(backing))<=0,scalar=i==order;
    if(scalar)tickets[i]=l.reserveToken(x,y);else objects[i]=l.reserve(x,y);
    boolean ok=scalar?tickets[i]!=0:objects[i]!=null;check(ok==(chargeOk&&physicalOk));
    if(ok){check(!(scalar?peer.acknowledgeReclaimToken(tickets[i]):peer.acknowledgeReclaim(objects[i])));c=c.add(u(x));p=p.add(u(y));admits++;}
    else{denies++;if(chargeOk&&!physicalOk)physical++;if(!chargeOk&&physicalOk)charged++;}
    usage(l,c,p);usage(peer,BigInteger.ZERO,BigInteger.ZERO);
    invalid(()->l.reserve(0,1));invalid(()->l.reserveToken(2,1));usage(l,c,p);
   }
   for(int i:new int[]{order,1-order}){
    if(tickets[i]!=0){check(l.acknowledgeReclaimToken(tickets[i]));check(!l.acknowledgeReclaimToken(tickets[i]));}
    else if(objects[i]!=null){check(l.acknowledgeReclaim(objects[i]));check(!l.acknowledgeReclaim(objects[i]));}
    else continue;
    c=c.subtract(u(sizes[i][0]));p=p.subtract(u(sizes[i][1]));usage(l,c,p);
   }
   usage(l,BigInteger.ZERO,BigInteger.ZERO);cases++;
  }
  check(cases==10368&&admits==5442&&denies==15294&&physical==6910&&charged==2710);
  System.out.println("DUAL_U64_PASS cases=10368 admits=5442 denies=15294 physical_only=6910 charge_only=2710");
  var exec=Executors.newFixedThreadPool(2);
  try{
   for(int round=0;round<64;round++){
    var l=new PhysicalReservationLedgerV1(10,7,2);var gate=new CyclicBarrier(3);var hold=new CyclicBarrier(3);
    Callable<Boolean> work=()->{gate.await(5,TimeUnit.SECONDS);long t=l.reserveToken(1,4);hold.await(5,TimeUnit.SECONDS);if(t==0)return false;check(l.acknowledgeReclaimToken(t));return true;};
    var a=exec.submit(work);var b=exec.submit(work);gate.await(5,TimeUnit.SECONDS);hold.await(5,TimeUnit.SECONDS);check(a.get(5,TimeUnit.SECONDS)^b.get(5,TimeUnit.SECONDS));usage(l,BigInteger.ZERO,BigInteger.ZERO);
   }
  }finally{exec.shutdownNow();}
  System.out.println("BACKING_CONTENTION_PASS rounds=64");
 }
}
