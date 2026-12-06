import dev.oreslang.runtime.ActorMiddlewarePipeline;
import dev.oreslang.runtime.ActorMiddlewareValuePipeline;
import dev.oreslang.runtime.SupervisorMiddlewarePolicySlot;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class CheckSupervisorPolicySlot {
    private static void require(boolean b) { if (!b) throw new AssertionError("policy slot invariant"); }
    private static void rejects(Runnable r) {
        try { r.run(); throw new AssertionError("expected rejection"); }
        catch (IllegalStateException expected) { /* expected */ }
    }
    private static void typedPipeline() {
        var request = new ActorMiddlewarePipeline.Envelope("req", Map.of());
        var terminal = new CompletableFuture<String>();
        var old = ActorMiddlewareValuePipeline.<String>fromSupervisorPath(List.of(List.of()),List.of(),Set.of(),r->terminal);
        var next = ActorMiddlewareValuePipeline.<String>fromSupervisorPath(List.of(List.of()),List.of(),Set.of(),r->CompletableFuture.completedFuture("new"));
        var slot = new SupervisorMiddlewarePolicySlot<>(1,old,2,2);
        var lease = slot.acquire();
        var observation = lease.policy().invoke(request,()->false);
        require(observation.toCompletableFuture().cancel(false));
        require(slot.publish(1,next));
        require(slot.retains(1) && slot.retainedGenerations()==2);
        var fresh = slot.acquire();
        require(fresh.generation()==2 && fresh.policy()==next);
        rejects(slot::acquire);
        require(!slot.publish(1,old) && !slot.publish(2,old));
        terminal.complete("old");
        require(((ActorMiddlewareValuePipeline.Reply<String>)observation.toCompletableFuture().join()).value().equals("old"));
        require(slot.retains(1)); // Logical completion is not cleanup.
        lease.releaseAfterCleanup();
        require(!slot.retains(1) && slot.activePins()==1);
        rejects(lease::releaseAfterCleanup); rejects(lease::policy);
        require(slot.publish(2,old));
        fresh.releaseAfterCleanup();
        require(slot.retainedGenerations()==1 && slot.activePins()==0);
    }
    private static void untypedPipeline() {
        var request = new ActorMiddlewarePipeline.Envelope("req", Map.of());
        var terminal = new CompletableFuture<ActorMiddlewarePipeline.Outcome>();
        var old = ActorMiddlewarePipeline.fromSupervisorPath(List.of(List.of()),List.of(),Set.of(),r->terminal);
        var next = ActorMiddlewarePipeline.fromSupervisorPath(List.of(List.of()),List.of(),Set.of(),r->CompletableFuture.completedFuture(new ActorMiddlewarePipeline.Outcome(200,"new")));
        var slot = new SupervisorMiddlewarePolicySlot<>(1,old,2,2);
        var lease = slot.acquire();
        var pending = lease.policy().invoke(request,()->false);
        require(slot.publish(1,next));
        var fresh=slot.acquire();
        require(fresh.policy().invoke(request,()->false).toCompletableFuture().join().body().equals("new"));
        require(!pending.toCompletableFuture().isDone());
        terminal.complete(new ActorMiddlewarePipeline.Outcome(200,"old"));
        require(pending.toCompletableFuture().join().body().equals("old") && slot.retains(1));
        lease.releaseAfterCleanup(); fresh.releaseAfterCleanup();
        require(slot.activePins()==0 && slot.retainedGenerations()==1);
    }
    private static void await(CountDownLatch latch) {
        try { require(latch.await(5,TimeUnit.SECONDS)); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    public static void main(String[] args) throws Exception {
        typedPipeline(); untypedPipeline();
        var max = new SupervisorMiddlewarePolicySlot<>(Long.MAX_VALUE,"last",2,2);
        require(!max.publish(Long.MAX_VALUE,"wrapped") && max.generation()==Long.MAX_VALUE);
        var single = new SupervisorMiddlewarePolicySlot<>(1,"a",1,1);
        var held=single.acquire(); require(!single.publish(1,"b")); held.releaseAfterCleanup();
        require(single.publish(1,"b") && !single.retains(1));
        int trials=0;
        try(var pool=Executors.newFixedThreadPool(2)) {
            for(int i=0;i<512;i++) {
                var slot=new SupervisorMiddlewarePolicySlot<>(1,"old",2,2);
                var go=new CountDownLatch(1);
                var a=pool.submit(()->{await(go);return slot.acquire();});
                var b=pool.submit(()->{await(go);return slot.publish(1,"new");});
                go.countDown(); var pin=a.get(5,TimeUnit.SECONDS); require(b.get(5,TimeUnit.SECONDS));
                require(pin.policy().equals(pin.generation()==1?"old":"new"));
                require(slot.retains(pin.generation()) && slot.generation()==2);
                pin.releaseAfterCleanup();
                require(slot.activePins()==0 && slot.retainedGenerations()==1 && !slot.retains(1));
                trials++;
            }
        }
        System.out.printf("PASS: 4 deterministic groups; %d concurrent acquire/publish trials%n",trials);
    }
}
