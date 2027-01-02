package dev.oreslang.runtime.persistence;

import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Receipt;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * The states of several event-sourced actors at one moment.
 *
 * <pre>
 * hold every actor, each when its earlier commands are done
 * check in the store that this program still owns all of them
 * take their states, and let them go on
 * </pre>
 *
 * An actor waits for no transaction when it opens. So if its owner is still the same, nobody
 * else has changed it since then, and all states that are held are those of the moment of the
 * first check.
 */
final class EventSourcedReadV1 {
    private EventSourcedReadV1() {}

    /**
     * Gives one reply for each actor, COMMITTED with its state or the reason why there is none.
     * The actors must be different ones. Start this where transactions over them start, see
     * EventSourcedTransactionV1.commitInOrder.
     */
    static CompletionStage<List<Reply>> read(EventSourcedJournalV2 store, List<EventSourcedActorV1> actors) {
        List<CompletableFuture<Reply>> replies = new ArrayList<>();
        // Null for an actor that cannot be held, because it has stopped.
        List<CompletableFuture<CompletableFuture<Receipt>>> held = new ArrayList<>();
        for (EventSourcedActorV1 actor : actors) {
            CompletableFuture<Reply> reply = new CompletableFuture<>();
            CompletableFuture<CompletableFuture<Receipt>> mine = new CompletableFuture<>();
            replies.add(reply);
            held.add(mine);
            reply.thenRun(() -> mine.complete(null)); // No effect if it is held.
            actor.hold(reply, (part, fault, settled) -> mine.complete(settled));
        }
        all(held).thenRun(() -> {
            if (held.stream().anyMatch(one -> one.join() == null)) {
                for (var one : held) if (one.join() != null) one.join().complete(null);
                return;
            }
            store.async(() -> {
                List<RuntimeException> problems = new ArrayList<>();
                for (EventSourcedActorV1 actor : actors) {
                    RuntimeException problem = null;
                    try { actor.checkOwner(); } catch (RuntimeException error) { problem = error; }
                    problems.add(problem);
                }
                return problems;
            }).whenComplete((problems, error) -> {
                for (int i = 0; i < actors.size(); i++) {
                    Throwable mine = error != null ? error : problems.get(i);
                    if (mine == null) held.get(i).join().complete(null);
                    else held.get(i).join().completeExceptionally(EventSourcedActorV1.cause(mine));
                }
            });
        });
        return all(replies).thenApply(done -> replies.stream().map(CompletableFuture::join).toList());
    }

    private static CompletableFuture<Void> all(List<? extends CompletableFuture<?>> some) {
        return CompletableFuture.allOf(some.toArray(CompletableFuture[]::new));
    }
}
