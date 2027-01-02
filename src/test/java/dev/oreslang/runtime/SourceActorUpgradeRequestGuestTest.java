package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.ActorUpgrade.Outcome;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Typed requests that are open while the actor changes its code (spec ch. 27
 * rule 19): each gets one answer, of the type its caller was promised.
 */
@Timeout(120)
final class SourceActorUpgradeRequestGuestTest {
    private static String desk(String answer, String value, String more) {
        return """
                define class Ping implements UnaryRequest<%1$s> as
                  pub val int n;
                end
                define class Probe implements UnaryRequest<bool> as
                  pub val bool enabled;
                end
                %3$s

                define serial actor Desk receives Ping | Probe sends %1$s | bool as
                  state { let int count = 0; }
                  receive(ActorMail<Ping | Probe> mail): void using state.read {
                    val prior = self.handle_state(critical-read |s| -> s.count);
                    do match mail.value over
                      on is Ping as val request -> { mail.respond_with(%2$s).unwrap(); }
                      on is Probe as val request -> { mail.respond_with(request.enabled).unwrap(); }
                    end
                  }
                end

                pub routine main(): void { return; }
                """.formatted(answer, value, more);
    }

    private static final String V1 = desk("int", "1000 + request.n", "");
    private static final String V2 = desk("int", "2000 + request.n", "");
    private static final String V2_TEXT = desk("String", "\"text\"", "");

    /** v1 whose first request holds the turn, so that the rest queues up behind it. */
    private static final class Held extends AttoDelegatingActorExecutorV1 {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        Held(ActorRuntime.ActorCodeExecutor delegate) { super(delegate); }

        @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                           ActorRuntime.ActorInboxMail<Object> mail,
                                           ActorRuntime.ActorContext<Object> context) throws Exception {
            if (entered.getCount() > 0) {
                entered.countDown();
                assertTrue(release.await(30, TimeUnit.SECONDS));
            }
            super.receiveActor(type, state, mail, context);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        final ActorRuntime runtime;
        final ActorRuntime.ActorCodeExecutor v2;
        final Held v1;
        final ActorRuntime.ActorCodeExecutor started;
        final ActorRuntime.ActorRef<Object> ref;
        final OresFuture<ActorRuntime.SourceRequestOutcome> first;

        Fixture(String v1Source, String v2Source) throws Exception { this(v1Source, v2Source, true); }

        /** @param held whether the host holds the first receive, or that receive waits by itself */
        Fixture(String v1Source, String v2Source, boolean held) throws Exception {
            context.eval(Source.newBuilder(OresLanguage.ID, v1Source, "desk-v1.atto").buildLiteral());
            context.eval(Source.newBuilder(OresLanguage.ID, v2Source, "desk-v2.atto").buildLiteral());
            context.enter();
            try {
                OresContext guest = OresContext.get(null);
                runtime = guest.actors();
                v1 = new Held(guest.sourceActorExecutor("desk-v1.atto"));
                v2 = guest.sourceActorExecutor("desk-v2.atto");
                started = held ? v1 : guest.sourceActorExecutor("desk-v1.atto");
                ref = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), started, "Desk");
            } finally {
                context.leave();
            }
            ref.ready().get(10, TimeUnit.SECONDS);
            first = ping(1, 1);
            if (held) assertTrue(v1.entered.await(10, TimeUnit.SECONDS));
            else Thread.sleep(150); // it waits for longer
        }

        /** What a caller compiled with this version sends for {@code desk.request(new Ping(n))}. */
        OresFuture<ActorRuntime.SourceRequestOutcome> ping(int version, long n) { return ask(version, "Ping", n); }

        OresFuture<ActorRuntime.SourceRequestOutcome> ask(int version, String request, Object field) {
            return runtime.sourceRequest(ref, List.of("desk-v" + version + ".atto", "__root__", request, List.of(field)));
        }

        @Override public void close() throws Exception {
            try {
                v1.release.countDown();
                ref.stop();
                assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS), "actor stopped");
            } finally {
                context.close(true);
            }
        }
    }

    private static Object answer(OresFuture<ActorRuntime.SourceRequestOutcome> request) throws Exception {
        ActorRuntime.SourceRequestOutcome outcome = request.get(10, TimeUnit.SECONDS);
        assertTrue(outcome.ok(), () -> String.valueOf(outcome.error()));
        try (ActorRuntime.SourceReplyPacket packet = outcome.value()) { return packet.data(); }
    }

    private static void assertRefused(OresFuture<ActorRuntime.SourceRequestOutcome> request) throws Exception {
        ActorRuntime.SourceRequestOutcome outcome = request.get(10, TimeUnit.SECONDS);
        assertFalse(outcome.ok());
        assertEquals(ActorRuntime.SourceRequestError.NOT_ACCEPTED, outcome.error().code(), () -> String.valueOf(outcome.error()));
    }

    /** The old code answers what it was asked, and nobody gets an answer of another type. */
    @Test
    void aChangedAnswerTypeLeavesOpenRequestsToTheOldCode() throws Exception {
        try (Fixture f = new Fixture(V1, V2_TEXT)) {
            var queued = f.ping(1, 2);
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            assertRefused(f.ping(1, 3));
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            assertEquals(1001L, answer(f.first));
            assertEquals(1002L, answer(queued));
            assertRefused(f.ping(1, 4));
            assertEquals("text", answer(f.ping(2, 5)));
        }
    }

    private static String waits(String kind, String value) {
        return """
                define class Ping implements UnaryRequest<int> as
                  pub val int n;
                end

                define %s Desk receives Ping sends int as
                  state { let int count = 0; }
                  susp receive(ActorMail<Ping> mail): void using state.read {
                    val prior = self.handle_state(critical-read |s| -> s.count);
                    val n = mail.value.n;
                    if n < 3 { await process.sleep_async(600); }
                    if n == 9 { panic! new Error("asked"); }
                    mail.respond_with(%s + n).unwrap();
                  }
                end

                pub routine main(): void { return; }
                """.formatted(kind, value);
    }

    /** A receive that waits keeps its caller over the upgrade, and answers with the code that it began with. */
    @Test
    void aReceiveThatWaitsAnswersWithTheOldCode() throws Exception {
        for (String kind : List.of("serial actor", "actor")) {
            try (Fixture f = new Fixture(waits(kind, "1000"), waits(kind, "2000"), false)) {
                var second = f.ping(1, 2); // an ordinary actor begins this one too
                Thread.sleep(100);
                var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
                var during = f.ping(1, 3);
                assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome(), kind);
                assertEquals(1001L, answer(f.first), kind);
                assertEquals(kind.equals("actor") ? 1002L : 2002L, answer(second), kind);
                assertEquals(2003L, answer(during), kind);
                assertEquals(2004L, answer(f.ping(2, 4)), kind);
            }
        }
    }

    /** Every caller of a receive that waits hears of a failure or a stop, and hears it once. */
    @Test
    void everyOpenRequestIsToldWhenTheActorFailsOrStops() throws Exception {
        try (Fixture f = new Fixture(waits("actor", "1000"), waits("actor", "2000"), false)) {
            var second = f.ping(1, 2);
            Thread.sleep(100);
            assertFalse(f.ping(1, 9).get(10, TimeUnit.SECONDS).ok());
            assertFalse(f.first.get(10, TimeUnit.SECONDS).ok());
            assertFalse(second.get(10, TimeUnit.SECONDS).ok());
        }
        try (Fixture f = new Fixture(waits("actor", "1000"), waits("actor", "2000"), false)) {
            var second = f.ping(1, 2);
            Thread.sleep(100);
            f.ref.cancel();
            assertFalse(f.first.get(10, TimeUnit.SECONDS).ok());
            assertFalse(second.get(10, TimeUnit.SECONDS).ok());
        }
        // A graceful stop answers every message that was sent before it.
        for (String kind : List.of("serial actor", "actor"))
        try (Fixture f = new Fixture(waits(kind, "1000"), waits(kind, "2000"), false)) {
            var second = f.ping(1, 2);
            f.ref.gracefulStop();
            assertEquals(1001L, answer(f.first));
            assertEquals(1002L, answer(second));
        }
    }

    /** With the same answer type the new code answers queued requests, and callers of both versions. */
    @Test
    void anUnchangedAnswerTypeGoesToTheNewCode() throws Exception {
        try (Fixture f = new Fixture(V1, V2)) {
            var queued = f.ping(1, 2);
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            var waiting = f.ping(1, 3);
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            assertEquals(1001L, answer(f.first));
            assertEquals(2002L, answer(queued));
            assertEquals(2003L, answer(waiting));
            assertEquals(2004L, answer(f.ping(1, 4)));
            assertEquals(2005L, answer(f.ping(2, 5)));
        }
    }

    /** Only the request whose answer changed is old mail; the other one goes to the new code. */
    @Test
    void anotherRequestOfTheSameActorIsNotHeldUp() throws Exception {
        String marked = V2_TEXT.replace("request.enabled", "!request.enabled");
        try (Fixture f = new Fixture(V1, marked)) {
            var before = f.ask(1, "Probe", true);
            var old = f.ping(1, 2);
            var after = f.ask(1, "Probe", true);
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            var waiting = f.ask(1, "Probe", true);
            assertRefused(f.ping(1, 3));
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            assertEquals(true, answer(before));
            assertEquals(1002L, answer(old));
            assertEquals(false, answer(after));
            assertEquals(false, answer(waiting));
            assertEquals(false, answer(f.ask(1, "Probe", true)));
        }
    }

    /** A request with other fields is another request, whatever its name. */
    @Test
    void aChangedRequestFieldIsOldMail() throws Exception {
        String renamed = V2.replace("pub val int n;", "pub val int m;").replace("request.n", "request.m");
        try (Fixture f = new Fixture(V1, renamed)) {
            var queued = f.ping(1, 2);
            var upgrade = f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2));
            f.v1.release.countDown();
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            assertEquals(1002L, answer(queued));
            assertRefused(f.ping(1, 3));
            assertEquals(2004L, answer(f.ping(2, 4)));
        }
    }

    /** A cancelled switch keeps every request and its answer type. */
    @Test
    void anExpiredDeadlineKeepsOpenRequests() throws Exception {
        try (Fixture f = new Fixture(V1, V2_TEXT)) {
            var queued = f.ping(1, 2);
            assertEquals(Outcome.ROLLED_BACK_DRAIN_TIMEOUT, f.ref.upgrade(ActorUpgrade.source_checkpoint(f.v2)
                    .drain_deadline(Duration.ofMillis(100))).get(10, TimeUnit.SECONDS).outcome());
            var later = f.ping(1, 3);
            f.v1.release.countDown();
            assertEquals(1001L, answer(f.first));
            assertEquals(1002L, answer(queued));
            assertEquals(1003L, answer(later));
        }
    }
}
