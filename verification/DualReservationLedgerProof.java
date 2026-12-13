import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import dev.atto.runtime.memory.PhysicalReservationLedgerV1.Receipt;
import java.util.concurrent.*;
public final class DualReservationLedgerProof {
    static void require(boolean v){if(!v)throw new AssertionError("dual ledger mismatch");}
    static void usage(PhysicalReservationLedgerV1 l,long c,long p){var u=l.usage();require(u.charged()==c&&u.reserved()==p&&l.used()==c);}
    public static void main(String[] args)throws Exception{
        long cases=0,admitted=0;
        for(int cap=1;cap<=6;cap++)for(int phys=1;phys<=8;phys++)
            for(int a=1;a<=4;a++)for(int p=a;p<=5;p++)for(int b=1;b<=4;b++)for(int q=b;q<=5;q++){
                var l=new PhysicalReservationLedgerV1(cap,phys,2);
                var r=l.reserve(a,p);boolean first=a<=cap&&p<=phys;require((r!=null)==first);
                long t=l.reserveToken(b,q);boolean second=b<=cap-(first?a:0)&&q<=phys-(first?p:0);require((t!=0)==second);
                usage(l,(first?a:0)+(second?b:0),(first?p:0)+(second?q:0));
                if(r!=null){require(l.acknowledgeReclaim(r)&&!l.acknowledgeReclaim(r));admitted++;}
                if(t!=0){require(l.acknowledgeReclaimToken(t)&&!l.acknowledgeReclaimToken(t));admitted++;}
                usage(l,0,0);cases++;
            }
        var pool=Executors.newFixedThreadPool(2);
        try{
            for(int k=0;k<64;k++)for(boolean chargeBinds:new boolean[]{false,true}){
                var l=new PhysicalReservationLedgerV1(chargeBinds?3:4,chargeBinds?4:5,2);
                long c=chargeBinds?2:1,p=chargeBinds?2:3;
                var gate=new CyclicBarrier(2);var a=pool.submit(()->{var r=l.reserve(c,p);gate.await(10,TimeUnit.SECONDS);if(r!=null)require(l.acknowledgeReclaim(r));return r!=null;});
                var b=pool.submit(()->{var t=l.reserveToken(c,p);gate.await(10,TimeUnit.SECONDS);if(t!=0)require(l.acknowledgeReclaimToken(t));return t!=0;});
                require(a.get(15,TimeUnit.SECONDS)^b.get(15,TimeUnit.SECONDS));usage(l,0,0);
            }
            for(int k=0;k<64;k++){
                var l=new PhysicalReservationLedgerV1(4,8,1);long t=l.reserveToken(3,7);require(t!=0);
                var a=pool.submit(()->l.acknowledgeReclaimToken(t));var b=pool.submit(()->l.acknowledgeReclaimToken(t));
                require(a.get(10,TimeUnit.SECONDS)^b.get(10,TimeUnit.SECONDS));usage(l,0,0);
                long next=l.reserveToken(3,7);require(next!=0&&next!=t&&!l.acknowledgeReclaimToken(t));require(l.acknowledgeReclaimToken(next));usage(l,0,0);
            }
        }finally{pool.shutdownNow();}
        var l=new PhysicalReservationLedgerV1(-1L,-1L,2);var foreign=new PhysicalReservationLedgerV1(-1L,-1L,2);
        Receipt r=l.reserve(-2L,-1L);require(r!=null&&l.reserveToken(1,1)==0&&!foreign.acknowledgeReclaim(r));usage(l,-2L,-1L);
        require(l.acknowledgeReclaim(r));usage(l,0,0);long token=l.reserveToken(-1L,-1L);require(token!=0&&!foreign.acknowledgeReclaimToken(token));usage(l,-1L,-1L);require(l.acknowledgeReclaimToken(token));usage(l,0,0);
        try{l.reserve(0,1);throw new AssertionError("zero charge");}catch(IllegalArgumentException expected){}
        try{l.reserveToken(2,1);throw new AssertionError("undersized reservation");}catch(IllegalArgumentException expected){}
        require(cases==9408);System.out.println("JAVA_DUAL_LEDGER_PASS cases="+cases+" admitted="+admitted+" contention=128 duplicate_races=64");
    }
}
