import dev.oreslang.runtime.ActorMiddlewarePipeline;
import dev.oreslang.runtime.ActorMiddlewareValuePipeline;
import dev.oreslang.runtime.SupervisorMiddlewarePolicySlot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.BiFunction;

public final class CheckMiddlewarePolicyLifecycle {
    private static final ActorMiddlewarePipeline.Envelope REQUEST =
        new ActorMiddlewarePipeline.Envelope("request", Map.of());
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("integrated middleware lifecycle invariant");
    }
    private static void rejects(Runnable r) {
        try { r.run(); throw new AssertionError("expected rejection"); }
        catch (IllegalStateException expected) { /* expected */ }
        catch (RuntimeException wrong) { throw new AssertionError("incorrect rejection type",wrong); }
    }
    private record Built<P>(P pipe, Runnable finish, Runnable fail, List<String> events) {}
    private static Built<ActorMiddlewarePipeline> untyped(String version) {
        var events = new ArrayList<String>();
        var root = new ActorMiddlewarePipeline.Stage(new ActorMiddlewarePipeline.Key("root",version),
            ActorMiddlewarePipeline.Phase.SUPERVISOR, (r,n) -> {
                events.add("root-in"); return n.proceed(r).thenApply(x -> {events.add("root-out"); return x;});
            },false);
        var branch = new ActorMiddlewarePipeline.Stage(new ActorMiddlewarePipeline.Key("branch",version),
            ActorMiddlewarePipeline.Phase.SUPERVISOR, (r,n) -> {
                events.add("branch-in"); return n.proceed(r).thenApply(x -> {events.add("branch-out"); return x;});
            },false);
        var child = new CompletableFuture<ActorMiddlewarePipeline.Outcome>();
        var pipe = ActorMiddlewarePipeline.fromSupervisorPath(List.of(List.of(root),List.of(branch)),
            List.of(),Set.of(),r -> {events.add("receive"); return child;});
        return new Built<>(pipe, () -> child.complete(new ActorMiddlewarePipeline.Outcome(200,version)),
            () -> child.completeExceptionally(new IllegalStateException("terminal failed")),events);
    }
    private static Built<ActorMiddlewareValuePipeline<String>> typed(String version) {
        var events = new ArrayList<String>();
        var root = ActorMiddlewareValuePipeline.Stage.<String>around(new ActorMiddlewarePipeline.Key("root",version),
            ActorMiddlewarePipeline.Phase.SUPERVISOR, (r,d,n) -> {
                events.add("root-in"); return n.proceed(r,d).thenApply(x -> {events.add("root-out"); return x;});
            },false);
        var branch = ActorMiddlewareValuePipeline.Stage.<String>around(new ActorMiddlewarePipeline.Key("branch",version),
            ActorMiddlewarePipeline.Phase.SUPERVISOR, (r,d,n) -> {
                events.add("branch-in"); return n.proceed(r,d).thenApply(x -> {events.add("branch-out"); return x;});
            },false);
        var child = new CompletableFuture<String>();
        var pipe = ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(List.of(root),List.of(branch)),
            List.of(),Set.of(),r -> {events.add("receive"); return child;});
        return new Built<>(pipe, () -> child.complete(version),
            () -> child.completeExceptionally(new IllegalStateException("terminal failed")),events);
    }
    private static void observe(CompletionStage<?> s, int action) {
        var copy = s.toCompletableFuture();
        switch (action) {
            case 0 -> require(copy.cancel(false));
            case 1 -> require(copy.complete(null));
            case 2 -> require(copy.completeExceptionally(new IllegalStateException("observer")));
            default -> throw new AssertionError();
        }
    }
    private static String value(Object outcome) {
        if (outcome instanceof ActorMiddlewarePipeline.Outcome x) return x.body();
        if (outcome instanceof ActorMiddlewareValuePipeline.Reply<?> x) return (String)x.value();
        throw new AssertionError("unexpected outcome");
    }
    private static <P> void trial(Built<P> old, Built<P> fresh,
            BiFunction<P, BooleanSupplier, CompletionStage<?>> invoke,
            int action, int disposition, boolean oldFirst) {
        var slot = new SupervisorMiddlewarePolicySlot<>(1,old.pipe(),2,3);
        var oldLease = slot.acquire();
        var cancelled = new AtomicBoolean();
        var observation = invoke.apply(oldLease.policy(),cancelled::get);
        var oldResult = observation.toCompletableFuture();
        var entered = List.of("root-in","branch-in","receive");
        var unwound = List.of("root-in","branch-in","receive","branch-out","root-out");
        require(old.events().equals(entered) && !oldResult.isDone());
        observe(observation, action);
        require(slot.publish(1,fresh.pipe()));
        var newLease = slot.acquire();
        var newResult = invoke.apply(newLease.policy(),()->false).toCompletableFuture();
        require(oldLease.generation()==1 && newLease.generation()==2);
        require(fresh.events().equals(entered) && !newResult.isDone());
        var drain = slot.drained().toCompletableFuture();
        observe(slot.drained(),action);
        slot.seal();
        rejects(slot::acquire); require(!slot.publish(2,old.pipe()));
        require(slot.retainedGenerations()==2 && !drain.isDone() && !oldResult.isDone());
        if (disposition==1) old.fail().run();
        else { if (disposition==2) cancelled.set(true); old.finish().run(); }
        if (disposition==0) {
            require(value(oldResult.join()).equals("old") && old.events().equals(unwound));
        } else {
            try { oldResult.join(); throw new AssertionError("expected failure"); }
            catch (CompletionException expected) { require(expected.getCause()!=null); }
            require(old.events().equals(entered));
        }
        fresh.finish().run();
        require(value(newResult.join()).equals("new") && fresh.events().equals(unwound));
        require(slot.activePins()==2 && slot.retainedGenerations()==2 && !drain.isDone());
        if (oldFirst) oldLease.releaseAfterCleanup(); else newLease.releaseAfterCleanup();
        require(slot.activePins()==1 && slot.retainedGenerations()==1 && !drain.isDone());
        require(slot.retains(oldFirst?2:1));
        if (oldFirst) newLease.releaseAfterCleanup(); else oldLease.releaseAfterCleanup();
        drain.join(); require(slot.isDrained() && slot.retainedGenerations()==0 && slot.activePins()==0);
        rejects(oldLease::releaseAfterCleanup); rejects(newLease::releaseAfterCleanup);
    }
    public static void main(String[] args) {
        int cases=0;
        for (int action=0;action<3;action++) for (int disposition=0;disposition<3;disposition++) {
            for (boolean oldFirst:new boolean[]{false,true}) {
                trial(untyped("old"),untyped("new"),(p,c)->p.invoke(REQUEST,c),action,disposition,oldFirst);
                trial(typed("old"),typed("new"),(p,c)->p.invoke(REQUEST,c),action,disposition,oldFirst);
                cases+=2;
            }
        }
        require(cases==36);
        System.out.println("PASS: 36 integrated typed/untyped policy replacement, seal and cleanup schedules");
    }
}
