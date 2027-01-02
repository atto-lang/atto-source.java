package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The conversations that one task, receive or hook has begun. Nobody else can reach the actors that
 * answer in them, so if it fails or is cancelled those actors are stopped.
 */
public final class SourceConversations {
    private final ArrayList<ActorRuntime.ActorRef<?>> begun = new ArrayList<>(1);
    private OresFuture<?> owner;
    private boolean watched;

    /** The task has started. */
    public void of(OresFuture<?> task) {
        Objects.requireNonNull(task, "task");
        synchronized (this) {
            owner = task;
            if (begun.isEmpty()) return;
            watched = true;
        }
        watch(task);
    }

    public void begin(ActorRuntime.ActorRef<?> actor) {
        OresFuture<?> task;
        synchronized (this) {
            begun.removeIf(earlier -> !earlier.isAlive());
            begun.add(Objects.requireNonNull(actor, "actor"));
            if (watched || owner == null) return;
            watched = true;
            task = owner;
        }
        watch(task);
    }

    private void watch(OresFuture<?> task) {
        task.whenCompleteRuntime((ignored, failure) -> {
            if (failure != null) stop();
        });
    }

    private void stop() {
        List<ActorRuntime.ActorRef<?>> left;
        synchronized (this) {
            left = List.copyOf(begun);
            begun.clear();
        }
        for (ActorRuntime.ActorRef<?> actor : left) actor.endConversation();
    }
}
