import dev.oreslang.runtime.ActorMiddlewarePipeline;
import dev.oreslang.runtime.ActorMiddlewareValuePipeline;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;

public final class CheckMiddlewareOwnedCompletion {
    private static void require(boolean ok) { if (!ok) throw new AssertionError("drain invariant"); }
    private static void observeOnly(CompletionStage<?> stage, int action) {
        var copy = stage.toCompletableFuture();
        switch (action) {
            case 0 -> require(copy.cancel(false));
            case 1 -> require(copy.complete(null));
            case 2 -> require(copy.completeExceptionally(new IllegalStateException("observer failed")));
            default -> throw new AssertionError("unexpected observer action");
        }
        require(copy.isDone());
    }
    private static void rejected(CompletableFuture<?> result) {
        require(result.isDone());
        try { result.join(); throw new AssertionError("expected failed parent"); }
        catch (CompletionException expected) { /* expected */ }
    }
    public static void main(String[] args) {
        var key = new ActorMiddlewarePipeline.Key("observer", "1");
        var request = new ActorMiddlewarePipeline.Envelope("test", Map.of());
        for (boolean fail : new boolean[]{false, true}) for (int observer = 0; observer < 3; observer++) {
            final int action = observer;
            var terminal = new CompletableFuture<ActorMiddlewarePipeline.Outcome>();
            var stage = new ActorMiddlewarePipeline.Stage(key, ActorMiddlewarePipeline.Phase.ACTOR,
                (req, next) -> {
                    var child = next.proceed(req);
                    observeOnly(child, action);
                    return CompletableFuture.failedFuture(new IllegalStateException("parent failed"));
                }, false);
            var pipeline = new ActorMiddlewarePipeline(List.of(), List.of(stage), Set.of(), req -> terminal);
            var observation = pipeline.invoke(request, () -> false);
            var outer = observation.toCompletableFuture();
            observeOnly(observation, action);
            require(!outer.isDone());
            require(!terminal.isDone());
            if (fail) terminal.completeExceptionally(new IllegalStateException("child failed"));
            else terminal.complete(new ActorMiddlewarePipeline.Outcome(200,"done"));
            rejected(outer);

            var valueTerminal = new CompletableFuture<String>();
            var valueStage = ActorMiddlewareValuePipeline.Stage.<String>around(key, ActorMiddlewarePipeline.Phase.ACTOR,
                (req, draft, next) -> {
                    var child = next.proceed(req, draft);
                    observeOnly(child, action);
                    return CompletableFuture.failedFuture(new IllegalStateException("parent failed"));
                }, false);
            var valuePipeline = new ActorMiddlewareValuePipeline<String>(List.of(), List.of(valueStage), Set.of(), req -> valueTerminal);
            var valueObservation = valuePipeline.invoke(request, () -> false);
            var valueOuter = valueObservation.toCompletableFuture();
            observeOnly(valueObservation, action);
            require(!valueOuter.isDone());
            require(!valueTerminal.isDone());
            if (fail) valueTerminal.completeExceptionally(new IllegalStateException("child failed"));
            else valueTerminal.complete("done");
            rejected(valueOuter);
        }
        System.out.println("PASS: twelve real pipeline drain scenarios, both observer boundaries");
    }
}
