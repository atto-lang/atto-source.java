import dev.oreslang.runtime.ActorMiddlewarePipeline;
import dev.oreslang.runtime.ActorMiddlewareValuePipeline;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Actual host pipeline checks; not guest execution or physical-reclamation evidence. */
public final class CheckSupervisorMiddlewareOrdering {
    private static final ActorMiddlewarePipeline.Envelope REQUEST =
        new ActorMiddlewarePipeline.Envelope("request", Map.of());
    private static final ActorMiddlewarePipeline.Key ROOT = new ActorMiddlewarePipeline.Key("root", "1");
    private static final ActorMiddlewarePipeline.Key BRANCH = new ActorMiddlewarePipeline.Key("branch", "1");
    private static final ActorMiddlewarePipeline.Key ACTOR = new ActorMiddlewarePipeline.Key("actor", "1");
    private static final IllegalStateException FAILURE = new IllegalStateException("parent failure");
    private static void require(boolean ok) { if (!ok) throw new AssertionError("supervisor middleware invariant"); }
    private static void rejected(CompletionStage<?> stage) {
        try { stage.toCompletableFuture().join(); throw new AssertionError("expected failure"); }
        catch (CompletionException expected) { require(expected.getCause() != null); }
    }
    private static void await(CountDownLatch gate) {
        try { require(gate.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private record Trial(CompletableFuture<?> outer, Supplier<CompletionStage<?>> next,
                         Runnable failParent, Runnable finishChild, AtomicInteger calls) {}
    private static Trial setup(boolean typed, ActorMiddlewarePipeline.Phase phase) {
        var calls = new AtomicInteger();
        var next = new AtomicReference<Supplier<CompletionStage<?>>>();
        if (typed) {
            var parent = new CompletableFuture<ActorMiddlewareValuePipeline.Outcome<String>>();
            var child = new CompletableFuture<String>();
            var stage = ActorMiddlewareValuePipeline.Stage.<String>around(ROOT, phase, (r,d,n) -> {
                next.set(() -> n.proceed(r,d)); return parent;
            }, false);
            var pipe = new ActorMiddlewareValuePipeline<String>(
                phase == ActorMiddlewarePipeline.Phase.SUPERVISOR ? List.of(stage) : List.of(),
                phase == ActorMiddlewarePipeline.Phase.ACTOR ? List.of(stage) : List.of(), Set.of(),
                r -> { calls.incrementAndGet(); return child; });
            var outer = pipe.invoke(REQUEST, () -> false).toCompletableFuture();
            return new Trial(outer, next.get(), () -> parent.completeExceptionally(FAILURE),
                () -> child.complete("done"), calls);
        }
        var parent = new CompletableFuture<ActorMiddlewarePipeline.Outcome>();
        var child = new CompletableFuture<ActorMiddlewarePipeline.Outcome>();
        var stage = new ActorMiddlewarePipeline.Stage(ROOT, phase, (r,n) -> {
            next.set(() -> n.proceed(r)); return parent;
        }, false);
        var pipe = new ActorMiddlewarePipeline(
            phase == ActorMiddlewarePipeline.Phase.SUPERVISOR ? List.of(stage) : List.of(),
            phase == ActorMiddlewarePipeline.Phase.ACTOR ? List.of(stage) : List.of(), Set.of(),
            r -> { calls.incrementAndGet(); return child; });
        var outer = pipe.invoke(REQUEST, () -> false).toCompletableFuture();
        return new Trial(outer, next.get(), () -> parent.completeExceptionally(FAILURE),
            () -> child.complete(new ActorMiddlewarePipeline.Outcome(200,"done")), calls);
    }
    private static void check(Trial t, CompletionStage<?> child) {
        int count = t.calls.get();
        require(count == 0 || count == 1);
        if (count == 0) { require(t.outer.isDone()); rejected(child); }
        else { require(!t.outer.isDone()); t.finishChild.run(); child.toCompletableFuture().join(); }
        require(t.outer.isDone()); rejected(t.outer);
        rejected(t.next.get()); require(t.calls.get() == count);
    }
    private static void ordering(boolean typed) {
        var events = new ArrayList<String>();
        if (typed) {
            var stages = new ArrayList<ActorMiddlewareValuePipeline.Stage<String>>();
            for (var key : List.of(ROOT, BRANCH, ACTOR)) {
                var phase = key == ACTOR ? ActorMiddlewarePipeline.Phase.ACTOR : ActorMiddlewarePipeline.Phase.SUPERVISOR;
                stages.add(ActorMiddlewareValuePipeline.Stage.around(key, phase, (r,d,n) -> {
                    events.add(key.id()+":in"); return n.proceed(r,d).thenApply(v -> {events.add(key.id()+":out"); return v;});
                }, false));
            }
            var p = new ActorMiddlewareValuePipeline<String>(stages.subList(0,2),stages.subList(2,3),Set.of(),r->{events.add("receive");return CompletableFuture.completedFuture("ok");});
            p.invoke(REQUEST,()->false).toCompletableFuture().join();
        } else {
            var stages = new ArrayList<ActorMiddlewarePipeline.Stage>();
            for (var key : List.of(ROOT, BRANCH, ACTOR)) {
                var phase = key == ACTOR ? ActorMiddlewarePipeline.Phase.ACTOR : ActorMiddlewarePipeline.Phase.SUPERVISOR;
                stages.add(new ActorMiddlewarePipeline.Stage(key,phase,(r,n)->{
                    events.add(key.id()+":in");return n.proceed(r).thenApply(v->{events.add(key.id()+":out");return v;});
                },false));
            }
            var p = new ActorMiddlewarePipeline(stages.subList(0,2),stages.subList(2,3),Set.of(),r->{events.add("receive");return CompletableFuture.completedFuture(new ActorMiddlewarePipeline.Outcome(200,"ok"));});
            p.invoke(REQUEST,()->false).toCompletableFuture().join();
        }
        require(events.equals(List.of("root:in","branch:in","actor:in","receive","actor:out","branch:out","root:out")));
    }
    public static void main(String[] args) throws Exception {
        int concurrent = 0, deterministic = 0;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (boolean typed : new boolean[]{false,true}) {
                ordering(typed); deterministic++;
                for (var phase : ActorMiddlewarePipeline.Phase.values()) {
                    var before = setup(typed,phase); before.failParent.run(); check(before,before.next.get()); deterministic++;
                    var after = setup(typed,phase); var accepted = after.next.get(); after.failParent.run(); check(after,accepted); deterministic++;
                    for (int i=0;i<128;i++) {
                        var t=setup(typed,phase); var start=new CountDownLatch(1);
                        var a=pool.submit(()->{await(start);return t.next.get();});
                        var b=pool.submit(()->{await(start);t.failParent.run();});
                        start.countDown(); var stage=a.get(5,TimeUnit.SECONDS); b.get(5,TimeUnit.SECONDS);
                        check(t,stage); concurrent++;
                    }
                }
            }
        } finally { pool.shutdownNow(); }
        require(deterministic==10&&concurrent==512);
        System.out.printf("PASS: %d deterministic scenarios, %d concurrent trials%n",deterministic,concurrent);
    }
}
