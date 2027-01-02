package dev.oreslang.runtime.persistence;

import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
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
import java.util.concurrent.locks.LockSupport;

/**
 * What a program asks of its event-sourced actors, and the answers, as text. This
 * is the other side of std.distributed.transaction in the shared library. The rules are those
 * of EventSourcedCallsV1.hpp in atto-source.llvm: change them together.
 *
 * <p>A text is a list of items: a length in code points, a colon and the item. A request is
 * "submit" or "commit", the operation ID, and one item for each command. That item is a list
 * too: the namespace, the actor type, the key, the number of the case if the command is an
 * enum, and the fields in stored order.
 *
 * <p>"read" has no operation ID, and each of its items is only the namespace, the actor type
 * and the key. The answer is "read", an empty item, and one item for each actor: the number of
 * the case if the state is an enum, and the fields in stored order.
 *
 * <p>The answer to a command is "committed", "refused", "conflict", "fault", "unavailable" or "unknown", then
 * a reason or an empty item, and then two items for each refusal: the number of the command,
 * from 0, and its reason.
 *
 * <p>Each actor opens when its first command comes, and lives in one of the journals, see
 * EventSourcedJournalsV1. Everything here runs on the store's thread.
 */
public final class EventSourcedCallsV1 implements AutoCloseable {
    /** Another program can have an actor, and then a command is tried again for this long. */
    private static final long PATIENCE = TimeUnit.SECONDS.toNanos(12);
    private static final int MOST_OPEN = 1024;
    /**
     * How often a program looks for transactions between journals that another one has left
     * open. The second look that finds the same one ends it.
     */
    private static final long LOOK_MILLIS = 5000;
    private static final int MOST_LOOKED = 64;

    private record Type(String namespace, String actorType) {}
    private record Name(Type type, String key) {}
    private static final class Open {
        final EventSourcedActorV1 actor;
        /** Requests that are not answered yet. */
        int waiting;
        Open(EventSourcedActorV1 actor) { this.actor = actor; }
    }
    /** A read has no operation and no commands. */
    private record Request(boolean one, String operation, List<Name> names, List<Object> commands,
                           CompletableFuture<String> answer, long end) {}

    private final EventSourcedJournalsV1 journals;
    private final int mostOpen;
    private final EventSourcedJournalV2 first; // Its thread is that of all journals.
    private final Map<Type, EventSourcedProgramV1> programs = new HashMap<>();
    /** The actor that was used last is at the end. */
    private final LinkedHashMap<Name, Open> open = new LinkedHashMap<>(16, 0.75f, true);
    private boolean closed;

    /** The host chooses the files, never the program. Their order must always be the same. */
    public EventSourcedCallsV1(List<Path> files, List<EventSourcedProgramV1> programs) {
        this(new EventSourcedJournalsV1(files, "default"), programs, MOST_OPEN);
        try { number(); }
        catch (RuntimeException | Error error) { journals.close(); throw error; }
        if (journals.size() > 1) // Not in step with others.
            first.every(LOOK_MILLIS + ThreadLocalRandom.current().nextInt(5, 61), () -> journals.finishOpen(MOST_LOOKED));
    }

    /** This does not look for open transactions by itself. */
    EventSourcedCallsV1(EventSourcedJournalsV1 journals, List<EventSourcedProgramV1> programs, int mostOpen) {
        this.journals = journals;
        this.first = journals.at(0);
        this.mostOpen = mostOpen;
        for (EventSourcedProgramV1 program : programs)
            if (this.programs.put(new Type(program.namespace(), program.actorType()), program) != null) {
                journals.close();
                throw new JournalError("ACTOR_TYPE_TWICE");
            }
    }

    private void number() {
        for (long end = System.nanoTime() + PATIENCE;;) {
            try { journals.number(); return; }
            catch (JournalError error) { // Another program can do the same now.
                if (!error.getMessage().equals("STALE_EPOCH") || System.nanoTime() - end >= 0)
                    throw new JournalError("cannot use the journals: " + error.getMessage(), error);
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextInt(5, 61)));
            }
        }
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
        first.async(() -> {
            closed = true;
            open.values().forEach(one -> one.actor.stop());
            open.clear();
            return null;
        });
        journals.close();
    }

    private void onStore(CompletableFuture<String> answer, Runnable work) {
        first.async(() -> { work.run(); return null; }).exceptionally(error -> {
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
        List<String> shown = new ArrayList<>();
        CompletionStage<Result> result;
        if (request.operation() == null) {
            List<EventSourcedActorV1> different = actors.stream().distinct().toList();
            result = EventSourcedReadV1.read(first, different).thenApply(replies -> {
                for (Reply reply : replies)
                    if (reply.status() != Status.COMMITTED)
                        return new Result(reply.status() == Status.STALE ? Status.STALE : Status.UNAVAILABLE, -1, reply.detail(), List.of(), List.of());
                for (int i = 0; i < actors.size(); i++)
                    shown.add(shown(programs.get(request.names().get(i).type()).stateType(), replies.get(different.indexOf(actors.get(i))).state()));
                return new Result(Status.COMMITTED, -1, "", List.of(), List.of());
            });
        } else if (request.one()) {
            result = actors.get(0).submit(request.operation(), request.commands().get(0)).thenApply(reply ->
                new Result(reply.status(), -1, reply.detail(), List.of(reply), reply.status() == Status.REFUSED ? List.of(0) : List.of()));
        } else {
            List<Command> commands = new ArrayList<>();
            for (int i = 0; i < actors.size(); i++) commands.add(new Command(actors.get(i), request.commands().get(i)));
            result = EventSourcedTransactionV1.commitInOrder(journals, request.operation(), commands);
        }
        result.whenComplete((done, error) -> onStore(request.answer(), () -> {
            for (int i = 0; i < taken.size(); i++) {
                Open one = taken.get(i);
                one.waiting--;
                // The next command opens it again, and that also settles what is stored.
                if (one.actor.stopped()) open.remove(request.names().get(i), one);
            }
            if (error != null) request.answer().complete(status("unknown", EventSourcedActorV1.code(error)));
            else if (!again(done) || closed || System.nanoTime() - request.end() >= 0)
                request.answer().complete(shown.isEmpty() ? text(done) : status("read", "") + String.join("", shown));
            // Two programs that want the same actors must not try in step.
            else first.later(ThreadLocalRandom.current().nextInt(5, 61), () -> onStore(request.answer(), () -> start(runtime, request)));
        }));
    }

    private Open take(ActorRuntime runtime, Name name) {
        Open one = open.get(name);
        if (one != null && one.actor.stopped()) one = null;
        if (one == null) {
            close(mostOpen - 1);
            EventSourcedJournalV2 journal = journal(name);
            one = new Open(EventSourcedActorV1.openForProgram(runtime, journal, stream -> journals.take(journal, stream), name.key(), programs.get(name.type())));
            open.put(name, one);
        }
        one.waiting++;
        return one;
    }

    private EventSourcedJournalV2 journal(Name name) { return journals.at(journals.place(name.type().namespace(), name.type().actorType(), name.key())); }

    /** Closes actors that nobody waits for, those first that were not used for the longest time. */
    private void close(int most) {
        for (Iterator<Open> all = open.values().iterator(); open.size() > most && all.hasNext();) {
            Open one = all.next();
            if (one.waiting > 0) continue;
            one.actor.stop();
            all.remove();
        }
    }

    /**
     * Whether another program has taken one of the actors, or it waits for a transaction, or it
     * has stopped for another command. Nothing is stored then.
     */
    private static boolean again(Result result) {
        return result.status() == Status.STALE
            || result.status() == Status.UNAVAILABLE && AGAIN.contains(result.detail());
    }
    private static final List<String> AGAIN = List.of("CLOSED", "STALE_EPOCH", "STREAM_RESERVED");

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

    private static String shown(EventSourcedTypeV1 type, Object state) {
        if (type.cases().isEmpty()) return item(item("" + state));
        EventSourcedValueV1 value = (EventSourcedValueV1) state;
        StringBuilder out = new StringBuilder();
        if (type.isEnum()) out.append(item("" + (type.cases().indexOf(type.named(value.name())) + 1)));
        for (Object field : value.values()) out.append(item("" + field));
        return item(out.toString());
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
        long end = System.nanoTime() + PATIENCE;
        if (!parts.isEmpty() && parts.get(0).equals("read")) {
            List<Name> names = new ArrayList<>();
            for (String part : parts.subList(1, parts.size())) {
                List<String> name = items(part);
                if (name.size() != 3) throw invalid();
                names.add(name(name));
            }
            if (names.isEmpty() || names.size() > EventSourcedJournalV2.MAX_STREAMS) throw new IllegalArgumentException("INVALID_READ");
            return new Request(false, null, names, List.of(), answer, end);
        }
        boolean one = !parts.isEmpty() && parts.get(0).equals("submit");
        if (parts.size() < 2 || !one && !parts.get(0).equals("commit") || one && parts.size() != 3) throw invalid();
        List<Name> names = new ArrayList<>();
        List<Object> commands = new ArrayList<>();
        for (String part : parts.subList(2, parts.size())) command(part, names, commands);
        // Before opening anything: a transaction with these is refused anyway.
        if (names.isEmpty() || names.size() > EventSourcedJournalV2.MAX_STREAMS) throw new IllegalArgumentException("INVALID_TRANSACTION");
        return new Request(one, parts.get(1), names, commands, answer, end);
    }

    /** From the first three items. */
    private Name name(List<String> parts) {
        Name name = new Name(new Type(parts.get(0), parts.get(1)), parts.get(2));
        if (!programs.containsKey(name.type())) throw new IllegalArgumentException("UNKNOWN_ACTOR_TYPE");
        first.stream(parts.get(0), parts.get(1), parts.get(2)); // Checks the key.
        return name;
    }

    private void command(String text, List<Name> names, List<Object> commands) {
        List<String> parts = items(text);
        if (parts.size() < 4) throw invalid();
        Name name = name(parts);
        EventSourcedTypeV1 type = programs.get(name.type()).commandType();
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
