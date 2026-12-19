package dev.atto.runtime.memory;

import java.util.Arrays;

/** Executes actual scoped native backing; not the general guest Array ABI. */
public final class GrowingArrayFailureCheck {
    private static void need(boolean b) { if(!b)throw new AssertionError("array rollback"); }
    private static void debt(MultiPoolReservationLedgerV1 l,long a,long b) {
        long[] x=new long[2]; need(l.snapshot_into(x)&&Arrays.equals(x,new long[]{a,b}));
    }
    public static void main(String[] args) {
        int rejected=0,retries=0;
        for(int budget=8;budget<=248;budget++) {
            var l=new MultiPoolReservationLedgerV1(new long[]{248,8},2);
            try(var peer=MultiPoolScopedAllocationV1.try_open(l,new boolean[]{false,true},new long[]{0,8})) {
                need(peer!=null); peer.write(1,0,(byte)91);
                for(int fault=1;fault<=2;fault++) {
                    debt(l,0,8);
                    if(fault==1) need(GrowingArrayBackingV1.open(l,budget,fault)==null);
                    else {
                        try { GrowingArrayBackingV1.open(l,budget,fault); throw new AssertionError("missing fault"); }
                        catch(IllegalStateException e) { need(e.getMessage().equals("injected array publication failure")); }
                    }
                    rejected++; debt(l,0,8); need(peer.read(1,0)==91);
                    try(var a=GrowingArrayBackingV1.try_open(l,budget)) {
                        need(a!=null); debt(l,248,8); need(a.add(Long.MIN_VALUE));
                        need(a.get(0)==Long.MIN_VALUE); need(GrowingArrayBackingV1.try_open(l,budget)==null);
                    }
                    retries++; debt(l,0,8); need(peer.read(1,0)==91);
                }
            }
            debt(l,0,0);
        }
        var tight=new MultiPoolReservationLedgerV1(new long[]{247,8},2);
        need(GrowingArrayBackingV1.try_open(tight,248)==null); debt(tight,0,0);
        var slots=new MultiPoolReservationLedgerV1(new long[]{248,8},1);
        try(var peer=MultiPoolScopedAllocationV1.try_open(slots,new boolean[]{false,true},new long[]{0,8})) {
            need(peer!=null); need(GrowingArrayBackingV1.try_open(slots,248)==null); debt(slots,0,8);
        }
        try(var a=GrowingArrayBackingV1.try_open(slots,248)) { need(a!=null); debt(slots,248,0); }
        debt(slots,0,0);
        need(rejected==482&&retries==482);
        System.out.println("MANAGED_ARRAY_FAILURE_PASS faults="+rejected+" retries="+retries+" pressure=2");
    }
}
