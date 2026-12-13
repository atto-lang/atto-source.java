package dev.oreslang.compiler;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;
import static dev.oreslang.compiler.NominalOccurrenceLedgerV1.*;

public final class VerifyNominalSupervisorHandoff {
    private static final String PATH = "a".repeat(64);
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("supervisor handoff invariant");
    }
    public static void main(String[] args) throws InterruptedException {
        var s = validate(PATH,List.of(new Type(0,List.of())),true);
        var original = new Origin(Channel.THROW,s.key(0),Payload.EXACT);
        var secondary = new Origin(Channel.ERR,s.key(0),Payload.EXACT);
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int round=0;round<2000;round++) {
                var l = new NominalOccurrenceLedgerV1(s,PATH,1,2);
                var h = l.supervisorHandoff();
                check(h==l.supervisorHandoff() && !h.claimed() && h.claim()==null);
                check(!l.offerToSupervisor(PATH));
                var primary = ((Accepted)l.tryIssue(PATH,original)).token();
                check(!l.offerToSupervisor(PATH) && h.claim()==null);
                var ready = new CountDownLatch(4);
                var done = new CountDownLatch(4);
                var wins = new AtomicInteger();
                var error = new AtomicReference<Throwable>();
                for(int i=0;i<4;i++) pool.execute(()->{
                    try {
                        ready.countDown();
                        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                        while(!h.claimed()) {
                            var claimed = h.claim();
                            if(claimed!=null) {
                                check(claimed==l);
                                check(claimed.sealed() && claimed.containedOrigin()==secondary);
                                check(claimed.containedPrimary()==primary && claimed.origin(PATH,primary)==original);
                                check(claimed.retainedResponsibility()==2 && claimed.issued()==1);
                                check(claimed.containmentReason()==EmergencyReason.CAPACITY);
                                check(!claimed.trap(PATH,primary) && !claimed.retire(PATH,primary));
                                wins.incrementAndGet();
                                break;
                            }
                            if(System.nanoTime()-deadline>=0) throw new AssertionError("claim timeout");
                            Thread.onSpinWait();
                        }
                        check(h.claim()==null);
                    } catch(Throwable failure) { error.compareAndSet(null,failure); }
                    finally { done.countDown(); }
                });
                check(ready.await(5,TimeUnit.SECONDS));
                check(l.admitCleanupOrContain(PATH,primary,secondary)==Emergency.CONTAINED);
                check(!l.offerToSupervisor("wrong"));
                check(l.offerToSupervisor(PATH));
                check(!l.offerToSupervisor(PATH));
                check(done.await(5,TimeUnit.SECONDS));
                if(error.get()!=null) throw new AssertionError(error.get());
                check(wins.get()==1 && h.claimed() && h.claim()==null);
                check(l.containedOrigin()==secondary && l.retainedResponsibility()==2);
            }
        }
        System.out.println("PASS 2000 four-contender supervisor handoffs; STRUCTURAL_ONLY");
    }
}
