package dev.oreslang.runtime;

public final class ProxyStreamCreditLedgerV1Harness {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int histories = 0, checks = 0;
        for (int budget=0; budget<=3; budget++) {
            for (int code=0; code<20736; code++) {
                var ledger = new ProxyStreamCreditLedgerV1(2,budget);
                var a = ledger.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,budget);
                var b = ledger.open(ProxyStreamCreditLedgerV1.Direction.REVERSE,1,budget);
                check(a != null && b != null);
                var handles = new ProxyStreamCreditLedgerV1.Handle[]{a,b};
                int[] sent = {0,0}, acked = {0,0};
                int encoded=code;
                for (int step=0;step<4;step++) {
                    int op=encoded%12; encoded/=12;
                    int i=op/6, v=op%3;
                    int total=sent[0]-acked[0]+sent[1]-acked[1];
                    boolean expected,actual;
                    if (op%6<3) {
                        expected=v>0 && total+v<=budget;
                        actual=ledger.reserve(handles[i],v);
                        if(expected) sent[i]+=v;
                    } else {
                        expected=v>=acked[i] && v<=sent[i];
                        actual=ledger.ack(handles[i],v);
                        if(expected) acked[i]=v;
                    }
                    check(actual==expected);
                    check(ledger.outstanding()==sent[0]-acked[0]+sent[1]-acked[1]);
                    checks++;
                }
                histories++;
            }
        }
        var l=new ProxyStreamCreditLedgerV1(1,Long.MAX_VALUE);
        var a=l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,Long.MAX_VALUE);
        check(l.open(ProxyStreamCreditLedgerV1.Direction.REVERSE,1,1)==null);
        check(l.reserve(a,Long.MAX_VALUE) && l.ack(a,Long.MAX_VALUE));
        check(l.reserve(a,Long.MAX_VALUE) && l.ack(a,-2L));
        check(l.reserve(a,1) && !l.reserve(a,1) && l.ack(a,-1L));
        check(l.retireAfterDisposal(a));
        var b=l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,1);
        check(!l.reserve(a,1) && !l.ack(a,0) && !l.retireAfterDisposal(a));
        var foreign=new ProxyStreamCreditLedgerV1(1,1);
        var f=foreign.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,1);
        check(!l.reserve(f,1) && l.reserve(b,1));
        check(l.retireAfterDisposal(b) && l.outstanding()==0);
        System.out.printf("PASS: %d histories; %d transitions; stale, foreign, direction, overflow and retirement controls%n",histories,checks);
    }
}
