import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
public final class PrimitiveReservationTicketsV1 {
 static void check(boolean x){if(!x)throw new AssertionError("primitive ticket invariant");}
 public static void main(String[] args){
  var a=new PhysicalReservationLedgerV1(12,2);var b=new PhysicalReservationLedgerV1(12,2);
  long x=a.reserveToken(4),y=a.reserveToken(8);check(x!=0&&y!=0&&x!=y&&a.used()==12);
  check(!b.acknowledgeReclaimToken(x)&&b.used()==0);
  check(a.acknowledgeReclaimToken(x)&&a.used()==8);
  check(!a.acknowledgeReclaimToken(x)&&a.used()==8);
  long z=a.reserveToken(4);check(z!=0&&z!=x&&z!=y&&a.used()==12);
  check(a.acknowledgeReclaimToken(y)&&a.acknowledgeReclaimToken(z)&&a.used()==0);
  check(!a.acknowledgeReclaimToken(y)&&!a.acknowledgeReclaimToken(0)&&!a.acknowledgeReclaimToken(-1L));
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
  // Warm the primitive API, then measure only the current thread's heap allocations.
  var bean=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
  if(!bean.isThreadAllocatedMemorySupported())throw new AssertionError("thread allocation counter unavailable");
  bean.setThreadAllocatedMemoryEnabled(true);
  var measured=new PhysicalReservationLedgerV1(1,1);
  for(int i=0;i<20000;i++){long token=measured.reserveToken(1);check(token!=0);check(measured.acknowledgeReclaimToken(token));}
  long thread=Thread.currentThread().getId(),before=bean.getThreadAllocatedBytes(thread);
  for(int i=0;i<100000;i++){long token=measured.reserveToken(1);check(token!=0);check(measured.acknowledgeReclaimToken(token));}
  long allocated=bean.getThreadAllocatedBytes(thread)-before;
  check(allocated==0);
  System.out.println("JAVA_PRIMITIVE_TICKET_PASS operations=208204 measured_cycles=100000 allocated_bytes="+allocated+" stale_foreign_duplicate=3");
 }
}
