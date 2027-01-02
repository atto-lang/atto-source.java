package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The check itself: lives that the shared table allows, and steps that it does not. */
final class AttoActorBoundaryCheckV1Test {
    private final AtomicInteger stopped = new AtomicInteger();

    private AttoActorBoundaryCheckV1 actor() {
        return new AttoActorBoundaryCheckV1("test", stopped::incrementAndGet);
    }

    private AttoActorBoundaryCheckV1 serving() {
        var actor = actor();
        actor.spawn(false);
        actor.started();
        return actor;
    }

    private void refused(String event, Runnable step) {
        int before = stopped.get();
        var failure = assertThrows(IllegalStateException.class, step::run);
        assertTrue(failure.getMessage().contains("`" + event + "` cannot happen here"), failure.getMessage());
        assertEquals(before + 1, stopped.get());
    }

    @Test
    void ordinaryLives() {
        var actor = serving();
        actor.mail(2);
        actor.suspend();
        actor.mail(2); // another receive while the first one waits
        actor.ended();
        actor.ended();
        actor.stop();
        actor.shut();
        actor.over(false);

        var never = actor();
        never.spawn(false);
        never.shut();
        never.over(false);
        assertEquals(0, stopped.get());
    }

    @Test
    void restarts() {
        var actor = serving();
        actor.mail(1);
        actor.failed();
        actor.stop();
        actor.restarted(true); // `stop!` does not prevent it
        actor.failed(); // the start fails too
        actor.restarted(false);
        actor.started();
        actor.mail(1);
        actor.failed();
        actor.over(false);
        assertEquals(0, stopped.get());
    }

    @Test
    void upgrades() {
        var actor = serving();
        actor.mail(1);
        actor.route(false); // mail for the present code is left
        actor.route(true);
        actor.route(true);
        actor.suspend();
        actor.late(true);
        actor.ended();
        actor.switched(true);
        actor.mail(1);
        actor.route(true);
        actor.late(false);
        actor.route(false);
        actor.ended();
        actor.route(true);
        actor.switched(false);
        actor.route(true);
        actor.route(false);
        actor.shut();
        actor.over(false);
        assertEquals(0, stopped.get());
    }

    @Test
    void whatCannotHappen() {
        var early = actor();
        early.spawn(false);
        refused("a message was taken", () -> early.mail(1));
        var twice = serving();
        refused("child.INIT_OK", twice::started);
        var two = serving();
        two.mail(1);
        refused("a message was taken", () -> two.mail(1));
        var full = serving();
        full.mail(1);
        full.suspend();
        refused("a message was taken", () -> full.mail(1));
        var code = serving();
        refused("child.SWITCH_OK", () -> code.switched(true));
        var frozen = serving();
        frozen.route(true);
        refused("a message was taken", () -> frozen.mail(1));
        var ended = serving();
        ended.shut();
        ended.failed();
        refused("slot.BACKOFF_ELAPSED", () -> ended.restarted(false));
        var gone = serving();
        gone.shut();
        gone.over(false);
        refused("child.PANIC", gone::failed);
        refused("child.OWNED_SETTLED", () -> gone.over(false));
    }

    /** A guard of the table that this check never makes true would hide a rule. */
    @Test
    void theTableHasOneAnswer() {
        unique(AttoSupervisorBoundaryV1.CHILD);
        unique(AttoSupervisorBoundaryV1.SLOT);
    }

    private static <S, E, G, M> void unique(List<AttoSupervisorBoundaryV1.Row<S, E, G, M>> rows) {
        Set<List<Object>> seen = new HashSet<>();
        for (var row : rows) assertTrue(seen.add(List.of(row.state(), row.event(), row.guard())), row.toString());
    }
}
