import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
public final class PrimitiveReservationTicketsV1 {
 static void check(boolean x){if(!x)throw new AssertionError("primitive ticket invariant");}
 static void check(boolean x,String message){if(!x)throw new AssertionError(message);}
 public static void main(String[] args) throws InterruptedException {
  var a=new PhysicalReservationLedgerV1(12,2);var b=new PhysicalReservationLedgerV1(12,2);
  long x=a.reserveToken(4),y=a.reserveToken(8),foreign=b.reserveToken(4);
  check(x!=0&&y!=0&&x!=y&&foreign!=0&&b.used()==4);
  check(!b.acknowledgeReclaimToken(x)&&b.used()==4,"foreign ticket must not reclaim a live reservation");
  check(foreign!=x,"two live ledgers must not mint the same token");
  check(b.acknowledgeReclaimToken(foreign)&&b.used()==0);
  check(a.acknowledgeReclaimToken(x)&&a.used()==8);
  check(!a.acknowledgeReclaimToken(x)&&a.used()==8);
  long z=a.reserveToken(4);check(z!=0&&z!=x&&z!=y&&a.used()==12);
  check(a.acknowledgeReclaimToken(y)&&a.acknowledgeReclaimToken(z)&&a.used()==0);
  check(!a.acknowledgeReclaimToken(y)&&!a.acknowledgeReclaimToken(0)&&!a.acknowledgeReclaimToken(-1L));
  // Independent ledger namespaces remain unique even when each ledger issues its first ticket.
  var identities=new java.util.HashSet<Long>();
  for(int i=0;i<4096;i++){
   var ledger=new PhysicalReservationLedgerV1(1,1);
   long ticket=ledger.reserveToken(1);
   check(ticket!=0&&identities.add(ticket));
  }
  // Object and primitive receipt APIs must never claim the same slot.
  var mixed=new PhysicalReservationLedgerV1(8,1);
  var objectReceipt=mixed.reserve(4);check(objectReceipt!=null);
  check(mixed.reserveToken(4)==0);check(mixed.used()==4);
  check(mixed.acknowledgeReclaim(objectReceipt));long afterObject=mixed.reserveToken(4);
  check(afterObject!=0&&mixed.reserve(4)==null);
  check(mixed.acknowledgeReclaimToken(afterObject)&&mixed.used()==0);
  // Allocation-free path can run at capacity without constructing Receipt instances.
  long[] tickets=new long[4096];var many=new PhysicalReservationLedgerV1(4096,4096);
  for(int i=0;i<tickets.length;i++){tickets[i]=many.reserveToken(1);check(tickets[i]!=0);}
  for(long ticket:tickets)check(many.acknowledgeReclaimToken(ticket));
  check(many.used()==0);
  // Contended admission: cap 7, two simultaneous four-byte requests.
  for(int round=0;round<64;round++){
   var contended=new PhysicalReservationLedgerV1(7,2);
   var ready=new java.util.concurrent.CountDownLatch(2);
   var start=new java.util.concurrent.CountDownLatch(1);
   long[] results=new long[2];Throwable[] failures=new Throwable[2];
   Thread[] workers=new Thread[2];
   for(int i=0;i<2;i++){final int slot=i;workers[i]=new Thread(()->{
    try{ready.countDown();start.await();results[slot]=contended.reserveToken(4);}
    catch(Throwable e){failures[slot]=e;}
   });workers[i].start();}
   ready.await();start.countDown();for(Thread worker:workers)worker.join();
   check(failures[0]==null&&failures[1]==null);
   check((results[0]!=0)^(results[1]!=0));check(contended.used()==4);
   check(contended.acknowledgeReclaimToken(results[0]!=0?results[0]:results[1]));
   check(contended.used()==0);long reused=contended.reserveToken(7);
   check(reused!=0&&contended.acknowledgeReclaimToken(reused)&&contended.used()==0);
  }
  // Sequence exhaustion fails closed and does not recycle the last issued ticket.
  var exhausted=new PhysicalReservationLedgerV1(1,1);
  var sequence=PhysicalReservationLedgerV1.class.getDeclaredField("nextTicketSequence");
  sequence.setAccessible(true);
  sequence.setLong(exhausted,(1L<<40)-2L);
  long last=exhausted.reserveToken(1);check(last!=0&&last!=-1L);
  check(exhausted.reserveToken(1)==0L);
  check(exhausted.acknowledgeReclaimToken(last));
  check(exhausted.reserveToken(1)==0L);
  // Warm the primitive API, then measure only the current thread's heap allocations.
  var bean=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
  if(!bean.isThreadAllocatedMemorySupported())throw new AssertionError("thread allocation counter unavailable");
  bean.setThreadAllocatedMemoryEnabled(true);
  var measured=new PhysicalReservationLedgerV1(1,1);
  for(int i=0;i<20000;i++){long token=measured.reserveToken(1);check(token!=0);check(measured.acknowledgeReclaimToken(token));}
  long thread=Thread.currentThread().threadId(),before=bean.getThreadAllocatedBytes(thread);
  for(int i=0;i<100000;i++){long token=measured.reserveToken(1);check(token!=0);check(measured.acknowledgeReclaimToken(token));}
  long allocated=bean.getThreadAllocatedBytes(thread)-before;
  check(allocated==0);
  // Namespace exhaustion must not wrap to a previously issued ledger identity.
  var namespace=PhysicalReservationLedgerV1.class.getDeclaredField("NEXT_LEDGER_NAMESPACE");
  namespace.setAccessible(true);
  ((java.util.concurrent.atomic.AtomicInteger)namespace.get(null)).set(0x01000000);
  boolean exhaustedNamespace=false;
  try { new PhysicalReservationLedgerV1(1,1); }
  catch(IllegalStateException expected) { exhaustedNamespace=true; }
  check(exhaustedNamespace);
  System.out.println("JAVA_PRIMITIVE_TICKET_IDENTITY_PASS ledgers=4096 measured_cycles=100000 allocated_bytes="+allocated+" foreign_stale_duplicate_exhaustion=PASS contention_rounds=64");
 }
}
