package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ProxyStreamCreditLedgerV1Harness {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        int histories=0, checks=0;
        for(int budget=0;budget<=3;budget++) for(int code=0;code<65536;code++) {
            var l=new ProxyStreamCreditLedgerV1(2,budget);
            var hs=new ProxyStreamCreditLedgerV1.Handle[]{l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,budget),l.open(ProxyStreamCreditLedgerV1.Direction.REVERSE,1,budget)};
            int[] sent={0,0},acked={0,0},phase={0,0};int x=code;
            for(int step=0;step<4;step++) {
                int op=x%16;x/=16;int i=op/8,k=op%8;
                int total=sent[0]-acked[0]+sent[1]-acked[1];boolean want,got;
                if(k<3){want=phase[i]==0&&k>0&&total+k<=budget;got=l.reserve(hs[i],k);if(want)sent[i]+=k;}
                else if(k<6){int n=k-3;want=phase[i]==0&&n>=acked[i]&&n<=sent[i];got=l.ack(hs[i],n);if(want)acked[i]=n;}
                else if(k==6){want=phase[i]!=2;got=l.beginClose(hs[i]);if(want)phase[i]=1;}
                else{want=phase[i]==1;got=l.retireAfterDisposal(hs[i]);if(want){phase[i]=2;acked[i]=sent[i];}}
                check(got==want&&l.outstanding()==sent[0]-acked[0]+sent[1]-acked[1]);checks++;
            }
            histories++;
        }
        var l=new ProxyStreamCreditLedgerV1(1,Long.MAX_VALUE);
        var a=l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,Long.MAX_VALUE);
        check(l.open(ProxyStreamCreditLedgerV1.Direction.REVERSE,1,1)==null);
        check(l.reserve(a,Long.MAX_VALUE)&&l.ack(a,Long.MAX_VALUE));
        check(l.reserve(a,Long.MAX_VALUE)&&l.ack(a,-2L));
        check(l.reserve(a,1)&&!l.reserve(a,1)&&l.ack(a,-1L));
        check(!l.retireAfterDisposal(a)&&l.beginClose(a)&&l.retireAfterDisposal(a));
        var b=l.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,1);
        var foreign=new ProxyStreamCreditLedgerV1(1,1);
        var f=foreign.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,1);
        check(!l.reserve(a,1)&&!l.reserve(f,1)&&l.reserve(b,1));
        check(l.beginClose(b)&&!l.ack(b,1)&&l.outstanding()==1&&l.retireAfterDisposal(b)&&l.outstanding()==0);
        for(int i=0;i<1000;i++) {
            var race=new ProxyStreamCreditLedgerV1(1,1);
            var h=race.open(ProxyStreamCreditLedgerV1.Direction.FORWARD,1,1);
            check(race.reserve(h,1));
            var start=new CountDownLatch(1);var ack=new AtomicBoolean();var close=new AtomicBoolean();
            Thread t1=new Thread(()->{await(start);ack.set(race.ack(h,1));});
            Thread t2=new Thread(()->{await(start);close.set(race.beginClose(h));});
            t1.start();t2.start();start.countDown();t1.join();t2.join();
            check(close.get()&&race.outstanding()==(ack.get()?0:1));
            check(!race.reserve(h,1)&&!race.ack(h,1)&&race.retireAfterDisposal(h)&&race.outstanding()==0);
        }
        System.out.printf("PASS: %d histories; %d transitions; 1000 ACK/close races; boundary and identity controls%n",histories,checks);
    }
    private static void await(CountDownLatch start) {
        try { start.await(); } catch(InterruptedException e) {Thread.currentThread().interrupt();throw new AssertionError(e);}
    }
}
