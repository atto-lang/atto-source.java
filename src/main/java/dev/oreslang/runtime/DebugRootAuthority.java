package dev.oreslang.runtime;

import java.util.concurrent.Callable;

/** Context-local synchronous root-main authority. Never inherited by workers. */
final class DebugRootAuthority {
    private static final ThreadLocal<DebugRootAuthority> ACTIVE = new ThreadLocal<>();

    boolean active() { return ACTIVE.get() == this; }
    static boolean anyActive() { return ACTIVE.get() != null; }

    // The caller must already own the context's root scheduler turn. This is
    // not scheduler authentication, and the scope must not survive suspension.
    <T> T call(Callable<T> body) throws Exception {
        DebugRootAuthority previous = ACTIVE.get();
        ACTIVE.set(this);
        try {
            return body.call();
        } finally {
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        }
    }
}
