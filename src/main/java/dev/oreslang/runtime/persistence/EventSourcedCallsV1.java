package dev.oreslang.runtime.persistence;

import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.JournalError;
import dev.oreslang.runtime.persistence.EventSourcedTransactionV1.Command;
import dev.oreslang.runtime.persistence.EventSourcedTransactionV1.Result;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Commands that a program sends to its event-sourced actors, and the answers, as text. This
 * is the other side of std.distributed.transaction in the shared library. The rules are those
 * of EventSourcedCallsV1.hpp in atto-source.llvm: change them together.
 *
 * <p>A text is a list of items: a length in code points, a colon and the item. A request is
 * "submit" or "commit", the operation ID, and one item for each command. That item is a list
 * too: the namespace, the actor type, the key, the number of the case if the command is an
 * enum, and the fields in stored order.
 *
 * <p>An answer is "committed", "refused", "conflict", "fault", "unavailable" or "unknown", then
 * a reason or an empty item, and then two items for each refusal: the number of the command,
 * from 0, and its reason.
 *
 * <p>Each actor opens when its first command comes. Everything here runs on the store's thread.
 */
public final class EventSourcedCallsV1 implements AutoCloseable {
    /** Another program can have an actor, and then a command is tried again for this long. */
    private static final long PATIENCE = TimeUnit.SECONDS.toNanos(12);
    private static final int MOST_OPEN = 1024;

    private record Type(String namespace, String actorType) {}
    private record Name(Type type, String key) {}
    private static final class Open {
        final EventSourcedActorV1 actor;
        /** Requests that are not answered yet. */
        int waiting;
        Open(EventSourcedActorV1 actor) { this.actor = actor; }
    }
    private record Request(boolean one, String operation, List<Name> names, List<Object> commands,
                           CompletableFuture<String> answer, long end) {}

    private final EventSourcedJournalV2 journal;
    private final Map<Type, EventSourcedProgramV1> programs = new HashMap<>();
    /** The actor that was used last is at the end. */
    private final LinkedHashMap<Name, Open> open = new LinkedHashMap<>(16, 0.75f, true);
    private boolean closed;

    /** The host chooses the file, never the program. */
    public EventSourcedCallsV1(Path file, List<EventSourcedProgramV1> programs) {
        this(new EventSourcedJournalV2(file, "default"), programs);
    }

    EventSourcedCallsV1(EventSourcedJournalV2 journal, List<EventSourcedProgramV1> programs) {
        this.journal = journal;
        for (EventSourcedProgramV1 program : programs)
            if (this.programs.put(new Type(program.namespace(), program.actorType()), program) != null) throw new JournalError("ACTOR_TYPE_TWICE");
    }

    /** Requests for the same actor are done in their order. The answer comes on the store's thread. */
    public CompletionStage<String> call(ActorRuntime runtime, String text) {
        CompletableFuture<String> answer = new CompletableFuture<>();
        onStore(answer, () -> {
            Request request;
            try { request = read(text, answer); }
            catch (IllegalArgumentException | JournalError error) { answer.complete(status("fault", error.getMessage())); return; }
            start(runtime, request);
        });
        return answer.minimalCompletionStage();
    }

    /** Lets go of every actor. A command on its way to the disk can still be stored. */
    @Override public void close() {
        journal.async(() -> {
            closed = true;
            open.values().forEach(one -> one.actor.stop());
            open.clear();
            return null;
        });
        journal.close();
    }

    private void onStore(CompletableFuture<String> answer, Runnable work) {
        journal.async(() -> { work.run(); return null; }).exceptionally(error -> {
            answer.complete(status("unavailable", EventSourcedActorV1.code(error)));
            return null;
        });
    }

    private void start(ActorRuntime runtime, Request request) {
        List<Open> taken = new ArrayList<>();
        try { for (Name name : request.names()) taken.add(take(runtime, name)); }
        catch (RuntimeException | Error ending) { // The program is ending, or has no memory left.
            taken.forEach(one -> one.waiting--);
            throw ending;
        }
        List<EventSourcedActorV1> actors = taken.stream().map(one -> one.actor).toList();
        CompletionStage<Result> result;
        if (request.one()) {
            result = actors.get(0).submit(request.operation(), request.commands().get(0)).thenApply(reply ->
                new Result(reply.status(), -1, reply.detail(), List.of(reply), reply.status() == Status.REFUSED ? List.of(0) : List.of()));
        } else {
            List<Command> commands = new ArrayList<>();
            for (int i = 0; i < actors.size(); i++) commands.add(new Command(actors.get(i), request.commands().get(i)));
            result = EventSourcedTransactionV1.commitInOrder(request.operation(), commands);
        }
        result.whenComplete((done, error) -> onStore(request.answer(), () -> {
            for (int i = 0; i < taken.size(); i++) {
                Open one = taken.get(i);
                one.waiting--;
                // The next command opens it again, and that also settles what is stored.
                if (one.actor.stopped()) open.remove(request.names().get(i), one);
            }
            if (error != null) request.answer().complete(status("unknown", EventSourcedActorV1.code(error)));
            else if (!again(done) || closed || System.nanoTime() - request.end() >= 0) request.answer().complete(text(done));
            // Two programs that want the same actors must not try in step.
            else journal.later(ThreadLocalRandom.current().nextInt(5, 61), () -> onStore(request.answer(), () -> start(runtime, request)));
        }));
    }

    private Open take(ActorRuntime runtime, Name name) {
        Open one = open.get(name);
        if (one != null && one.actor.stopped()) one = null;
        if (one == null) {
            close(MOST_OPEN - 1);
            one = new Open(EventSourcedActorV1.openForProgram(runtime, journal, name.key(), programs.get(name.type())));
            open.put(name, one);
        }
        one.waiting++;
        return one;
    }

    /** Closes actors that nobody waits for, those first that were not used for the longest time. */
    private void close(int most) {
        for (Iterator<Open> all = open.values().iterator(); open.size() > most && all.hasNext();) {
            Open one = all.next();
            if (one.waiting > 0) continue;
            one.actor.stop();
            all.remove();
        }
    }

    /** Whether another program has taken one of the actors, or it has stopped for another command. Nothing is stored then. */
    private static boolean again(Result result) {
        return result.status() == Status.STALE
            || result.status() == Status.UNAVAILABLE && (result.detail().equals("CLOSED") || result.detail().equals("STALE_EPOCH"));
    }

    private static String text(Result result) {
        String reason = result.part() < 0 ? result.detail() : "command " + result.part() + ": " + result.detail();
        return switch (result.status()) {
            case COMMITTED -> status("committed", "");
            case CONFLICT -> status("conflict", "");
            case FAULT -> status("fault", reason);
            case STALE -> status("unavailable", result.detail());
            case FULL, UNAVAILABLE -> status("unavailable", reason);
            case OUTCOME_UNKNOWN -> status("unknown", reason);
            case REFUSED -> {
                StringBuilder out = new StringBuilder(status("refused", ""));
                for (int i : result.refusals()) out.append(item("" + i)).append(item(result.replies().get(i).detail()));
                yield out.toString();
            }
        };
    }

    private static String status(String word, String reason) { return item(word) + item(reason); }
    static String item(String text) { return text.codePointCount(0, text.length()) + ":" + text; }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("INVALID_REQUEST"); }

    static List<String> items(String text) {
        List<String> found = new ArrayList<>();
        for (int at = 0; at < text.length();) {
            int colon = text.indexOf(':', at);
            if (colon < 0) throw invalid();
            long points = number(text.substring(at, colon));
            if (points < 0 || points > text.length()) throw invalid();
            int end;
            try { end = text.offsetByCodePoints(colon + 1, (int) points); }
            catch (IndexOutOfBoundsException error) { throw invalid(); }
            found.add(text.substring(colon + 1, end));
            at = end;
        }
        return found;
    }

    private static long number(String text) {
        if (!text.matches("-?[0-9]+")) throw invalid();
        try { return Long.parseLong(text); }
        catch (NumberFormatException error) { throw invalid(); }
    }

    private Request read(String text, CompletableFuture<String> answer) {
        List<String> parts = items(text);
        boolean one = !parts.isEmpty() && parts.get(0).equals("submit");
        if (parts.size() < 2 || !one && !parts.get(0).equals("commit") || one && parts.size() != 3) throw invalid();
        List<Name> names = new ArrayList<>();
        List<Object> commands = new ArrayList<>();
        for (String part : parts.subList(2, parts.size())) command(part, names, commands);
        // Before opening anything: a transaction with these is refused anyway.
        if (names.isEmpty() || names.size() > EventSourcedJournalV2.MAX_STREAMS) throw new IllegalArgumentException("INVALID_TRANSACTION");
        return new Request(one, parts.get(1), names, commands, answer, System.nanoTime() + PATIENCE);
    }

    private void command(String text, List<Name> names, List<Object> commands) {
        List<String> parts = items(text);
        if (parts.size() < 4) throw invalid();
        Name name = new Name(new Type(parts.get(0), parts.get(1)), parts.get(2));
        EventSourcedProgramV1 program = programs.get(name.type());
        if (program == null) throw new IllegalArgumentException("UNKNOWN_ACTOR_TYPE");
        journal.stream(parts.get(0), parts.get(1), parts.get(2)); // Checks the key.
        EventSourcedTypeV1 type = program.commandType();
        int at = 3;
        Object command;
        if (type.cases().isEmpty()) command = scalar(type, parts.get(at++));
        else {
            long position = type.isEnum() ? number(parts.get(at++)) : 1;
            if (position < 1 || position > type.cases().size()) throw invalid();
            EventSourcedTypeV1.Case one = type.cases().get((int) position - 1);
            if (parts.size() - at != one.fields().size()) throw invalid();
            Map<String, Object> fields = new HashMap<>();
            for (EventSourcedTypeV1.Field field : one.fields()) fields.put(field.name(), scalar(field.type(), parts.get(at++)));
            command = type.value(one.name(), fields);
        }
        if (at != parts.size()) throw invalid();
        names.add(name);
        commands.add(command);
    }

    private static Object scalar(EventSourcedTypeV1 type, String text) {
        if (type.equals(EventSourcedTypeV1.INT)) return number(text);
        if (!type.equals(EventSourcedTypeV1.BOOL)) return text;
        if (!text.equals("true") && !text.equals("false")) throw invalid();
        return text.equals("true");
    }
}
