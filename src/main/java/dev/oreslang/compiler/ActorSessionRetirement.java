package dev.oreslang.compiler;

import java.util.List;

/** Internal host cleanup protocol; never a guest capability. */
final class ActorSessionRetirement {
    private ActorSessionRetirement() { }

    @FunctionalInterface interface Action<T> { void run(T value) throws Exception; }
    @FunctionalInterface interface Body<T> { T run() throws Exception; }

    static <T> T withCleanup(Body<T> body, Body<Void> cleanup) throws Exception {
        final T result;
        try {
            result = body.run();
        } catch (Exception | Error primary) {
            try {
                cleanup.run();
            } catch (Exception | Error secondary) {
                if (primary != secondary) primary.addSuppressed(secondary);
            } finally {
                if (primary instanceof InterruptedException) Thread.currentThread().interrupt();
            }
            throw primary;
        }
        cleanup.run();
        return result;
    }

    static <T> void retire(List<T> actors, Action<T> stop, Action<T> await) throws Exception {
        Throwable first = null;
        boolean interrupted = Thread.interrupted();
        try {
            for (Action<T> action : List.of(stop, await)) {
                for (T actor : actors) {
                    try {
                        action.run(actor);
                    } catch (Exception | Error failure) {
                        if (failure instanceof InterruptedException) interrupted = true;
                        if (first == null) first = failure;
                        else if (first != failure) first.addSuppressed(failure);
                    } finally {
                        // Clear temporarily so the remaining siblings can be joined.
                        interrupted |= Thread.interrupted();
                    }
                }
            }
            if (first instanceof Exception failure) throw failure;
            if (first instanceof Error failure) throw failure;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
