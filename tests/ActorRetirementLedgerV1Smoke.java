package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ActorRetirementLedgerV1Smoke {
    static void check(boolean ok) { if (!ok) throw new AssertionError("ledger invariant"); }
    static void deny(Runnable f, String expected) {
        try { f.run(); } catch (IllegalStateException e) { check(expected.equals(e.getMessage())); return; }
        throw new AssertionError("expected denial");
    }
    static class Record {
        final ActorRetirementLedgerV1.Ticket token;
        int stage;
        Record(ActorRetirementLedgerV1.Ticket t, int s) { token=t; stage=s; }
    }
    public static void main(String[] args) throws Exception {
        for (int seed=1; seed<=2048; seed++) {
            var rng=new Random(seed); var ledger=new ActorRetirementLedgerV1(3);
            var records=new ArrayList<Record>(); boolean closing=false, retired=false;
            for (int step=0; step<64; step++) {
                int op=step==40?5:rng.nextInt(7);
                var r=records.isEmpty()?new Record(null,0):records.get(rng.nextInt(records.size()));
                long live=records.stream().filter(x->x.stage!=0).count();
                var before=ledger.stats(); boolean rejected=false;
                switch(op) {
                    case 0 -> { if(closing||live==3){deny(ledger::begin_handler,closing?"closing":"full");rejected=true;} else records.add(new Record(ledger.begin_handler(),1)); }
                    case 1 -> { if(r.stage!=1||live==3){deny(()->ledger.launch_io(r.token),r.stage!=1?"obligation":"full");rejected=true;} else records.add(new Record(ledger.launch_io(r.token),2)); }
                    case 2 -> { if(r.stage!=2){deny(()->ledger.complete_io(r.token),"obligation");rejected=true;} else {ledger.complete_io(r.token);r.stage=3;} }
                    case 3 -> { if(r.stage!=3){deny(()->ledger.start_callback(r.token),"obligation");rejected=true;} else {ledger.start_callback(r.token);r.stage=1;} }
                    case 4 -> { if(r.stage!=1){deny(()->ledger.finish_handler(r.token),"obligation");rejected=true;} else {ledger.finish_handler(r.token);r.stage=0;} }
                    case 5 -> {ledger.close();closing=true;}
                    case 6 -> {boolean eligible=closing&&live==0;check(ledger.try_retire()==eligible);if(eligible)retired=true;}
                    default -> throw new AssertionError();
                }
                if(rejected)check(before.equals(ledger.stats()));
                int h=0,i=0,c=0;for(var x:records){if(x.stage==1)h++;else if(x.stage==2)i++;else if(x.stage==3)c++;}
                check(ledger.stats().equals(new ActorRetirementLedgerV1.Stats(h,i,c,closing,retired)));
            }
        }
        for(int j=0;j<256;j++) {
            var l=new ActorRetirementLedgerV1(2);var h=l.begin_handler();var t=l.launch_io(h);
            l.close();l.finish_handler(h);var go=new CountDownLatch(1);
            var wins=new AtomicInteger();var denials=new AtomicInteger();var error=new AtomicReference<Throwable>();
            Runnable complete=()->{try{go.await();try{l.complete_io(t);wins.incrementAndGet();}catch(IllegalStateException e){check("obligation".equals(e.getMessage()));denials.incrementAndGet();}}catch(Throwable e){error.compareAndSet(null,e);}};
            var a=new Thread(complete);var b=new Thread(complete);
            var c=new Thread(()->{try{go.await();check(!l.try_retire());}catch(Throwable e){error.compareAndSet(null,e);}});
            a.start();b.start();c.start();go.countDown();a.join();b.join();c.join();
            if(error.get()!=null)throw new AssertionError(error.get());
            check(wins.get()==1&&denials.get()==1);check(!l.try_retire());l.start_callback(t);check(!l.try_retire());l.finish_handler(t);check(l.try_retire());
            var next=new ActorRetirementLedgerV1(1);deny(()->next.complete_io(t),"obligation");
        }
        System.out.println("JAVA_RETIREMENT_LEDGER_PASS|histories=2048|transitions=131072|races=256|guest=no");
    }
}
