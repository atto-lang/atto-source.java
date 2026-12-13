import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import dev.atto.runtime.memory.PhysicalReservationLedgerV1.Receipt;
public final class PhysicalReservationLedgerV1Proof {
 static void require(boolean b){if(!b)throw new AssertionError("ledger mismatch");}
 public static void main(String[] args) throws Exception {
  long histories=0,steps=0,admissions=0,refunds=0,denials=0;
  for(int word=0;word<32768;word++){
   var l=new PhysicalReservationLedgerV1(7,2);var foreign=new PhysicalReservationLedgerV1(7,2);
   var outsider=foreign.reserve(1);Receipt[] receipts=new Receipt[2],stale=new Receipt[2];long[] charges=new long[2];
   int digits=word;
   for(int d=0;d<5;d++){
    int op=digits%8;digits/=8;int i=op%2;
    if(op<4){
     long size=op<2?3:5;
     if(receipts[i]==null){
      boolean accepted=charges[0]+charges[1]+size<=7;
      var r=l.reserve(size);require((r!=null)==accepted);
      if(accepted){receipts[i]=r;charges[i]=size;admissions++;}else denials++;
     }
    }else if(op<6){
     boolean expected=receipts[i]!=null;require(l.acknowledgeReclaim(receipts[i])==expected);
     if(expected){stale[i]=receipts[i];receipts[i]=null;charges[i]=0;refunds++;}else denials++;
    }else{require(!l.acknowledgeReclaim(stale[i]!=null?stale[i]:outsider));denials++;}
    require(l.used()==charges[0]+charges[1]&&foreign.used()==1);steps++;
   }
   for(var r:receipts)if(r!=null)require(l.acknowledgeReclaim(r));
   require(l.used()==0);histories++;
  }
  require(histories==32768&&steps==163840);
  System.out.printf("LEDGER_PASS histories=%d steps=%d admissions=%d refunds=%d denials=%d%n",histories,steps,admissions,refunds,denials);
  var full=new PhysicalReservationLedgerV1(-1L,1);var peer=new PhysicalReservationLedgerV1(-1L,1);
  var r=full.reserve(-1L);require(r!=null&&full.used()==-1L&&full.reserve(1)==null&&!peer.acknowledgeReclaim(r));
  require(full.acknowledgeReclaim(r)&&!full.acknowledgeReclaim(r));var next=full.reserve(1);
  require(next!=null&&!full.acknowledgeReclaim(r)&&full.used()==1&&full.acknowledgeReclaim(next));
  try{full.reserve(0);throw new AssertionError("zero accepted");}catch(IllegalArgumentException expected){}
  for(int round=0;round<128;round++){
   var ledger=new PhysicalReservationLedgerV1(7,2);
   var start=new java.util.concurrent.CountDownLatch(1);
   var held=new java.util.concurrent.CountDownLatch(2);
   var results=new Receipt[2];var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
   try{
    var futures=new java.util.ArrayList<java.util.concurrent.Future<?>>();
    for(int i=0;i<2;i++){final int k=i;futures.add(pool.submit(()->{start.await();results[k]=ledger.reserve(4);held.countDown();held.await();return null;}));}
    start.countDown();for(var f:futures)f.get(10,java.util.concurrent.TimeUnit.SECONDS);
    require((results[0]!=null)^(results[1]!=null));require(ledger.used()==4);
    for(var receipt:results)if(receipt!=null)require(ledger.acknowledgeReclaim(receipt));
    require(ledger.used()==0);
   }finally{pool.shutdownNow();}
  }
  System.out.println("CONCURRENT_LEDGER_PASS rounds=128 competitors=2");
 }
}
