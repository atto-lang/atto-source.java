package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;

/** Standalone deterministic host check, also runnable without Graal or JUnit. */
public final class ActorSessionRetirementCheck {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        var primary = new IllegalArgumentException("body");
        var stopError = new AssertionError("stop");
        var joinError = new IllegalStateException("join");
        var events = new ArrayList<String>();
        try {
            ActorSessionRetirement.withCleanup(() -> { throw primary; }, () -> {
                ActorSessionRetirement.retire(List.of(0, 1, 2), actor -> {
                    events.add("stop" + actor);
                    if (actor == 0) throw stopError;
                }, actor -> {
                    events.add("join" + actor);
                    if (actor == 1) throw joinError;
                });
                return null;
            });
            throw new AssertionError("expected body failure");
        } catch (IllegalArgumentException actual) {
            check(actual == primary, "primary identity");
            check(actual.getSuppressed().length == 1 && actual.getSuppressed()[0] == stopError, "cleanup attached");
            check(stopError.getSuppressed().length == 1 && stopError.getSuppressed()[0] == joinError, "join error retained");
        }
        check(events.equals(List.of("stop0", "stop1", "stop2", "join0", "join1", "join2")), "all stop before all join");
        var interruptEvents = new ArrayList<Integer>();
        try {
            ActorSessionRetirement.retire(List.of(0, 1), actor -> {}, actor -> {
                interruptEvents.add(actor);
                if (actor == 0) throw new InterruptedException("join interrupted");
                check(!Thread.currentThread().isInterrupted(), "remaining join can run");
            });
            throw new AssertionError("expected interruption");
        } catch (InterruptedException expected) {
            check(Thread.interrupted(), "interrupt restored");
        }
        check(interruptEvents.equals(List.of(0, 1)), "interrupt did not skip sibling");
        var cleanupFailure = new AssertionError("cleanup only");
        try {
            ActorSessionRetirement.withCleanup(() -> 7, () -> { throw cleanupFailure; });
            throw new AssertionError("expected cleanup failure");
        } catch (AssertionError actual) {
            check(actual == cleanupFailure, "cleanup failure not swallowed");
        }
        check(ActorSessionRetirement.withCleanup(() -> 7, () -> null) == 7, "successful result");
        try {
            ActorSessionRetirement.withCleanup(() -> { throw primary; }, () -> { throw primary; });
            throw new AssertionError("expected same failure");
        } catch (IllegalArgumentException actual) {
            check(actual == primary, "no self suppression");
        }
        Thread.currentThread().interrupt();
        ActorSessionRetirement.retire(List.of(0), actor -> check(!Thread.currentThread().isInterrupted(), "stop interrupt temporarily cleared"), actor -> {});
        check(Thread.interrupted(), "preexisting interrupt restored");
        System.out.println("PASS: primary identity, suppressed cleanup errors, sibling retirement order, interruption, cleanup-only failure, success, self-suppression, preexisting interrupt");
    }
}
