package dev.oreslang.runtime.persistence;

import dev.oreslang.compiler.EventSourcedActorSourceV1;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/** What the tests of event-sourced actors share. */
final class EventSourcedTestKit {
    private EventSourcedTestKit() {}

    interface Body { void run(ActorRuntime runtime, EventSourcedJournalV2 journal) throws Exception; }

    static String resource(String name) throws IOException {
        try (var input = EventSourcedTestKit.class.getResourceAsStream("/durable-actor/" + name)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static EventSourcedProgramV1 compile(Path folder, String source) throws Exception {
        Path output = Files.createTempDirectory(folder, "actor");
        EventSourcedActorSourceV1.compile(source, output);
        return EventSourcedActorSourceV1.load(output);
    }

    static void withJournal(Path file, Body body) throws Exception {
        try (var journal = new EventSourcedJournalV2(file, "tenant-a"); ActorRuntime runtime = new ActorRuntime()) {
            body.run(runtime, journal);
        }
    }

    static Reply get(CompletionStage<Reply> reply) throws Exception {
        return reply.toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    static Reply committed(Object state, long version) { return new Reply(Status.COMMITTED, state, version, false, ""); }
    /** The answer to a retry. It has no state. */
    static Reply again(long version) { return new Reply(Status.COMMITTED, null, version, true, ""); }
    static Reply refused(long version, boolean duplicate, String reason) {
        return new Reply(Status.REFUSED, null, version, duplicate, reason);
    }
    /** An answer about a command that is not stored. */
    static Reply not(Status status, String detail) { return new Reply(status, null, 0, false, detail); }

    /** Stores a command as one event, or n events of 1 for a command of -n. */
    static final class Counting implements EventSourcedProgramV1 {
        final int factor;
        Counting(int factor) { this.factor = factor; }
        @Override public String namespace() { return "demo.count"; }
        @Override public String actorType() { return "Counting.total"; }
        @Override public EventSourcedTypeV1 stateType() { return EventSourcedTypeV1.INT; }
        @Override public EventSourcedTypeV1 commandType() { return EventSourcedTypeV1.INT; }
        @Override public EventSourcedTypeV1 eventType() { return EventSourcedTypeV1.INT; }
        @Override public Object initialState() { return 0L; }
        @Override public byte[] replayRules() { byte[] rules = new byte[32]; rules[0] = (byte) factor; return rules; }
        @Override public Decision decide(Object state, Object command) {
            long n = (Long) command;
            return new Decision(n < 0 ? Collections.nCopies((int) -n, 1L) : List.of(command), null);
        }
        @Override public Object applyEvent(Object state, Object event) { return (Long) state + (Long) event * factor; }
    }
}
