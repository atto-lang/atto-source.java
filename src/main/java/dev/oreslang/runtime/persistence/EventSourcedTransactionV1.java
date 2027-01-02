package dev.oreslang.runtime.persistence;

import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Append;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Part;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Receipt;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * One command for each of several event-sourced actors, stored in one commit. Either all
 * of the actors change or none does, also after a crash. The rules are in "Transactions
 * over several actors" in atto-spec. If the actors live in several journals, the second
 * step is the work of EventSourcedJournalsV1.
 *
 * <pre>
 * take the actors, each when its earlier commands are done, and let each one decide
 * store everything in one SQLite transaction
 * let every actor take over its part, and reply
 * </pre>
 *
 * The actors are taken one by one, in the order of their journals and streams. So two
 * transactions that want the same ones never wait for each other. commitInOrder() waits for all
 * actors at once instead. It uses the threads of the actors and the store only.
 */
public final class EventSourcedTransactionV1 {
    /** One actor, and a command as for submit(). */
    public record Command(EventSourcedActorV1 actor, Object command) {}

    /**
     * REFUSED means that at least one actor said no. Then no actor has changed, and the
     * answer is stored like the refusal of one command.
     *
     * @param part the first actor that said no or has the problem, or -1 if it is not one of them
     * @param detail its reason, or a code
     * @param replies one for each actor, if the transaction is stored. In a refused one, all of
     *     them are REFUSED, and the detail is empty for an actor that would have said yes.
     * @param refusals every actor that said no, in the order of the commands
     */
    public record Result(Status status, int part, String detail, List<Reply> replies, List<Integer> refusals) {}

    private final EventSourcedJournalsV1 journals; // Null if all actors must be in one.
    private final String operation;
    private final List<Command> commands;
    private final int[] places;
    private final List<byte[]> identities = new ArrayList<>();
    private final List<Integer> order = new ArrayList<>();
    /** One for each actor that was asked, otherwise null. */
    private final List<CompletableFuture<Reply>> replies = new ArrayList<>();
    private final Part[] parts;
    private final RuntimeException[] faults;
    private final List<CompletableFuture<Receipt>> settled = new ArrayList<>();
    private final CompletableFuture<Result> result = new CompletableFuture<>();

    private EventSourcedTransactionV1(EventSourcedJournalsV1 journals, String operation, List<Command> commands) {
        this.journals = journals;
        this.places = new int[commands.size()];
        this.operation = operation;
        this.commands = commands;
        this.parts = new Part[commands.size()];
        this.faults = new RuntimeException[commands.size()];
    }

    /**
     * Retry with the same operation ID, the same actors and the same commands. The order does
     * not matter. The result can complete on an actor's turn, so dependent code must not block.
     */
    public static CompletionStage<Result> commit(String operation, List<Command> commands) { return commit(null, operation, commands); }

    /**
     * The actors can live in any of these journals, if they have no receiver for effects. No
     * later command for one of them overtakes this transaction. Start all transactions over
     * these actors with this, on one thread: otherwise two of them can wait for each other.
     */
    static CompletionStage<Result> commitInOrder(EventSourcedJournalsV1 journals, String operation, List<Command> commands) {
        return commit(journals, operation, commands);
    }

    private static CompletionStage<Result> commit(EventSourcedJournalsV1 journals, String operation, List<Command> commands) {
        EventSourcedTransactionV1 all = new EventSourcedTransactionV1(journals, operation, List.copyOf(commands));
        all.start();
        return all.result.minimalCompletionStage();
    }

    private void start() {
        int count = commands.size();
        if (count == 0 || count > EventSourcedJournalV2.MAX_STREAMS) { nothing(Status.FAULT, -1, "INVALID_TRANSACTION"); return; }
        for (int i = 0; i < count; i++) {
            EventSourcedActorV1 actor = commands.get(i).actor();
            places[i] = journals != null ? journals.indexOf(actor.journal()) : actor.journal() == commands.get(0).actor().journal() ? 0 : -1;
            if (places[i] < 0) { nothing(Status.FAULT, i, "DIFFERENT_STORES"); return; }
            for (int j = 0; j < i; j++)
                if (Arrays.equals(actor.stream(), commands.get(j).actor().stream())) { nothing(Status.FAULT, i, "SAME_ACTOR_TWICE"); return; }
        }
        for (int i = 0; i < count; i++) {
            // An effect has the name of its operation, and that can be another one for a later attempt.
            if (inSeveral() && commands.get(i).actor().sendsEffects()) { nothing(Status.FAULT, i, "NOT_SUPPORTED"); return; }
            try { identities.add(commands.get(i).actor().identity(operation, commands.get(i).command())); }
            catch (IllegalArgumentException error) { nothing(Status.FAULT, i, error.getMessage()); return; }
            order.add(i);
            replies.add(null);
            settled.add(null);
        }
        order.sort((a, b) -> places[a] != places[b] ? Integer.compare(places[a], places[b])
            : Arrays.compareUnsigned(commands.get(a).actor().stream(), commands.get(b).actor().stream()));
        if (journals == null) take(0);
        else takeAll();
    }

    private void takeAll() {
        AtomicInteger left = new AtomicInteger(order.size());
        AtomicReference<Runnable> problem = new AtomicReference<>();
        Runnable one = () -> {
            if (left.decrementAndGet() > 0) return;
            if (problem.get() == null) store();
            else problem.get().run();
        };
        for (int i : order) join(i, one, no -> {
            problem.compareAndSet(null, () -> release(no.status(), i, no.detail()));
            one.run();
        });
    }

    /** Calls one of them when it is this command's turn, or when the actor cannot take part. */
    private void join(int i, Runnable taken, Consumer<Reply> refused) {
        Command mine = commands.get(i);
        boolean[] proposed = {false};
        CompletableFuture<Reply> reply = new CompletableFuture<>();
        replies.set(i, reply); // First: the actor and the store can be faster than this thread.
        reply.thenAccept(no -> { if (!proposed[0]) refused.accept(no); });
        mine.actor().join(operation, mine.command(), identities.get(i), inSeveral() && i != order.get(0), reply, (part, fault, mySettled) -> {
            proposed[0] = true;
            parts[i] = part;
            faults[i] = fault;
            settled.set(i, mySettled);
            taken.run();
        });
    }

    private boolean inSeveral() { return Arrays.stream(places).anyMatch(place -> place != places[0]); }

    /** Each step starts when the one before is done, so only one thread at a time is here. */
    private void take(int at) {
        if (at == order.size()) { store(); return; }
        int i = order.get(at);
        // If it cannot take part, it has stopped, or too many commands wait.
        join(i, () -> take(at + 1), no -> release(no.status(), i, no.detail()));
    }

    private void store() {
        byte[] request = EventSourcedJournalV2.transactionRequest(
            commands.stream().map(one -> one.actor().stream()).toList(), identities);
        if (inSeveral()) { storeInSeveral(request); return; }
        int fault = -1;
        boolean refused = false;
        for (int i = parts.length - 1; i >= 0; i--) {
            if (faults[i] != null) fault = i;
            refused |= EventSourcedActorV1.refused(parts[i].append().reply());
        }
        List<Part> all = new ArrayList<>();
        for (Part part : parts) {
            Append mine = part.append();
            Append named = new Append(mine.operation(), request, mine.expected(), mine.events(), mine.reply(), mine.outbox(), mine.snapshot());
            all.add(new Part(part.stream(), part.epoch(), refused || fault >= 0 ? EventSourcedActorV1.giveWay(named) : named));
        }
        EventSourcedJournalV2 journal = commands.get(0).actor().journal();
        String why = fault >= 0 ? EventSourcedActorV1.code(faults[fault]) : Part.fit(all) ? null : "TOO_LARGE";
        if (why != null) {
            // Nothing is stored now, but an earlier attempt can be.
            int part = fault;
            journal.async(() -> journal.findAll(all)).whenComplete((receipts, error) -> {
                if (error != null) failed(error);
                else if (receipts != null) stored(receipts);
                else release(Status.FAULT, part, why);
            });
            return;
        }
        EventSourcedActorV1.Probe probe = commands.get(0).actor().probe();
        journal.async(() -> {
            probe.beforeAppend(operation);
            List<Receipt> receipts = journal.appendAll(all);
            probe.afterCommit(operation);
            return receipts;
        }).whenComplete((receipts, error) -> {
            if (error != null) failed(error);
            else stored(receipts);
        });
    }

    private void storeInSeveral(byte[] request) {
        journals.at(0).async(() -> journals.commit(operation, request, List.of(parts), places, faults)).whenComplete((end, error) -> {
            if (error != null) { failed(error); return; }
            for (int i = 0; i < places.length; i++)
                if (end.problems()[i] != null) settled.get(i).completeExceptionally(end.problems()[i]);
                else settled.get(i).complete(end.stored()[i]);
            CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).thenRun(() -> result.complete(new Result(end.status(), end.part(), end.detail(),
                end.replies() != null ? end.replies() : replies.stream().map(CompletableFuture::join).toList(), end.refusals())));
        });
    }

    /** All or none of it is on disk, and this is what the actors answered. */
    private void stored(List<Receipt> receipts) {
        List<Integer> refusals = new ArrayList<>();
        for (int i = 0; i < receipts.size(); i++) if (EventSourcedActorV1.refused(receipts.get(i).reply())) refusals.add(i);
        for (int i = 0; i < receipts.size(); i++) settled.get(i).complete(receipts.get(i));
        CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).thenRun(() -> {
            List<Reply> answers = replies.stream().map(CompletableFuture::join).toList();
            for (int i = 0; i < answers.size(); i++)
                if (answers.get(i).status() == Status.UNAVAILABLE) { nothing(Status.UNAVAILABLE, i, answers.get(i).detail()); return; }
            int first = refusals.isEmpty() ? -1 : refusals.get(0);
            result.complete(new Result(first < 0 ? Status.COMMITTED : Status.REFUSED, first,
                first < 0 ? "" : answers.get(first).detail(), answers, List.copyOf(refusals)));
        });
    }

    /** The problem of one actor does not stop the others, unless nobody knows what is stored. */
    private void failed(Throwable error) {
        Throwable cause = EventSourcedActorV1.cause(error);
        int only = cause instanceof EventSourcedJournalV2.JournalError known && !known.unknown ? known.part : -1;
        for (int i = 0; i < settled.size(); i++)
            if (only < 0 || only == i) settled.get(i).completeExceptionally(cause);
            else settled.get(i).complete(null);
        finish(EventSourcedActorV1.status(error), only, EventSourcedActorV1.code(error));
    }

    /** Nothing was stored, so the actors that wait for this transaction go on. */
    private void release(Status status, int part, String detail) {
        for (CompletableFuture<Receipt> one : settled) if (one != null) one.complete(null);
        finish(status, part, detail);
    }

    /** Replies when the actors have heard it too. */
    private void finish(Status status, int part, String detail) {
        CompletableFuture<?>[] all = replies.stream().filter(one -> one != null).toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(all).thenRun(() -> nothing(status, part, detail));
    }

    private void nothing(Status status, int part, String detail) { result.complete(new Result(status, part, detail, List.of(), List.of())); }
}
