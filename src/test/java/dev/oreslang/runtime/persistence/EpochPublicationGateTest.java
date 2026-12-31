package dev.oreslang.runtime.persistence;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

public final class EpochPublicationGateTest {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    // Independent scalar state oracle; a slot is one retained permit.
    private static long transitions;
    private static void history(int code) {
        var gate = new EpochPublicationGate(1, 2);
        var other = new EpochPublicationGate(1, 2);
        var foreign = other.beginTransition(2);
        EpochPublicationGate.Permit[] slots = new EpochPublicationGate.Permit[2];
        EpochPublicationGate.Transition ticket = null;
        long epoch=1, target=0; int live=0;
        boolean[] held=new boolean[2];
        for(int i=0;i<5;i++,code/=10) {
            int a=code%10;
            if(a<4) {
                int slot=a%2; long writer=a<2?1:2;
                if(!held[slot]) {
                    boolean expected=target==0 && writer==epoch && live<2;
                    slots[slot]=gate.tryAcquire(writer);
                    check((slots[slot]!=null)==expected);
                    if(expected){held[slot]=true;live++;}
                }
            } else if(a<6) {
                int slot=a-4;
                if(slots[slot]!=null) { slots[slot].close(); slots[slot].close(); }
                if(held[slot]) { held[slot]=false;live--; }
            } else if(a<8) {
                long next=a-4;
                boolean expected=target==0 && next>epoch;
                var candidate=gate.beginTransition(next);
                check((candidate!=null)==expected);
                if(expected){ticket=candidate;target=next;}
            } else {
                boolean expected=a==8 && target!=0 && live==0;
                check(gate.isDrained(ticket)==(target!=0&&live==0));
                check(gate.activate(a==8?ticket:foreign,target)==expected);
                if(expected){epoch=target;target=0;}
            }
            check(gate.currentEpoch()==epoch && gate.activePermits()==live);
            transitions++;
        }
    }
    public static void main(String[] args) throws Exception {
        for(int i=0;i<100000;i++)history(i);
        for(int i=0;i<128;i++) {
            var gate=new EpochPublicationGate(1,1);
            var start=new CountDownLatch(1);
            var permit=new AtomicReference<EpochPublicationGate.Permit>();
            var ticket=new AtomicReference<EpochPublicationGate.Transition>();
            var a=new Thread(()->{try{start.await();permit.set(gate.tryAcquire(1));}catch(InterruptedException e){throw new AssertionError(e);}});
            var b=new Thread(()->{try{start.await();ticket.set(gate.beginTransition(2));}catch(InterruptedException e){throw new AssertionError(e);}});
            a.start();b.start();start.countDown();a.join();b.join();
            var t=ticket.get(); check(t!=null);check(gate.tryAcquire(1)==null && gate.tryAcquire(2)==null);
            if(permit.get()!=null){check(!gate.isDrained(t));check(!gate.activate(t,2));permit.get().close();}
            check(gate.isDrained(t));check(!gate.activate(t,1));check(!gate.activate(t,3));
            check(gate.activate(t,2));check(!gate.activate(t,2));check(gate.tryAcquire(1)==null);
            try(var p=gate.tryAcquire(2)){check(p!=null);check(gate.tryAcquire(2)==null);}
            check(gate.activePermits()==0);
        }
        var end=new EpochPublicationGate(Long.MAX_VALUE,1);
        check(end.beginTransition(Long.MAX_VALUE)==null && end.beginTransition(Long.MIN_VALUE)==null);
        check(!end.activate(null,Long.MAX_VALUE));
        System.out.println("PASS histories=100000 transitions="+transitions+" concurrent_races=128");
    }
}
