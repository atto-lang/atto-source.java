import dev.atto.runtime.memory.*;
import java.util.Arrays;

public final class GuestPressureCheck {
    private static void need(boolean ok) { if (!ok) throw new AssertionError("guest pressure"); }
    private static void debt(MultiPoolReservationLedgerV1 ledger,long a,long b) {
        long[] out=new long[2]; need(ledger.snapshot_into(out)&&Arrays.equals(out,new long[]{a,b}));
    }
    private static void run(MultiPoolReservationLedgerV1 ledger,int budget,long index,int status,long... expected) {
        long[] output=new long[32]; Arrays.fill(output,-123L);
        var result=Guest0.run(ledger,index,budget,output);
        need(result.status()==status&&result.count()==expected.length);
        for(int i=0;i<output.length;i++)need(output[i]==(i<expected.length?expected[i]:-123L));
    }
    public static void main(String[] args) {
        int runs=0,denied=0,retries=0;
        for(int budget=8;budget<=248;budget++) {
            var ledger=new MultiPoolReservationLedgerV1(new long[]{248,8},2);
            try(var peer=MultiPoolScopedAllocationV1.try_open(ledger,new boolean[]{false,true},new long[]{0,8})) {
                need(peer!=null); peer.write(1,0,(byte)91);
                try(var blocker=GrowingArrayBackingV1.try_open(ledger,248)) {
                    need(blocker!=null); blocker.add(17);
                    run(ledger,budget,0,12);denied++;
                    need(blocker.get(0)==17);debt(ledger,248,8);
                }
                debt(ledger,0,8);
                for(long index:new long[]{Long.MIN_VALUE,-1,0,1,2,3,4294967296L,Long.MAX_VALUE}) {
                    if(budget<56)run(ledger,budget,index,12,1);
                    else if(index<0||index>=3)run(ledger,budget,index,10,1);
                    else run(ledger,budget,index,0,1,42,3);
                    runs++;debt(ledger,0,8);need(peer.read(1,0)==91);
                }
                retries++;
            }
            debt(ledger,0,0);
            var slots=new MultiPoolReservationLedgerV1(new long[]{248,8},1);
            try(var peer=MultiPoolScopedAllocationV1.try_open(slots,new boolean[]{false,true},new long[]{0,8})) {
                need(peer!=null);run(slots,budget,0,12);denied++;debt(slots,0,8);
            }
            if(budget<56)run(slots,budget,0,12,1);else run(slots,budget,0,0,1,42,3);
            retries++;debt(slots,0,0);
        }
        need(runs==1928&&denied==482&&retries==482);
        System.out.println("MANAGED_GUEST_PRESSURE_PASS runs="+runs+" denied="+denied+" retries="+retries);
    }
}
