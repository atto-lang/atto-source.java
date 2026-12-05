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
  // Allocation-free path can run at capacity without constructing Receipt instances.
  long[] tickets=new long[4096];var many=new PhysicalReservationLedgerV1(4096,4096);
  for(int i=0;i<tickets.length;i++){tickets[i]=many.reserveToken(1);check(tickets[i]!=0);}
  for(long ticket:tickets)check(many.acknowledgeReclaimToken(ticket));
  check(many.used()==0);
  System.out.println("JAVA_PRIMITIVE_TICKET_PASS operations=8204 stale_foreign_duplicate=3");
 }
}
