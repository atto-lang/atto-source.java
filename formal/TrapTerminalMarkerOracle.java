package dev.oreslang.runtime;

import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/** Host differential oracle: real TrapFailurePolicy, not a guest/compiler proof. */
public final class TrapTerminalMarkerOracle {
    static final class Panic extends RuntimeException {}
    static final class Terminal extends RuntimeException implements UntrappableTaskFailure {}
    static final class Ordinary extends RuntimeException {}
    enum Kind { ORDINARY, MARKER, PANIC, CANCEL, DENIAL, TIMEOUT, TYPED }
    static Throwable make(Kind k) {
        return switch (k) {
            case ORDINARY -> new Ordinary();
            case MARKER -> new Terminal();
            case PANIC -> new Panic();
            case CANCEL -> new CancellationException();
            case DENIAL -> new SecurityException();
            case TIMEOUT -> new TimeoutException();
            case TYPED -> GuestOrdinaryThrow.signal(GuestErrorValue.baseError("guest"));
        };
    }
    static boolean ordinary(Kind k, boolean catching, boolean root) {
        return switch (k) {
            case ORDINARY -> true;
            case TYPED -> root;
            case DENIAL, TIMEOUT -> catching;
            default -> false;
        };
    }
    static int checks;
    static void check(RuntimeException root, boolean expectedTrap, boolean expectedCatch, String label) {
        if (TrapFailurePolicy.isTrappable(root, Panic.class) != expectedTrap ||
            TrapFailurePolicy.isGuestCatchable(root, Panic.class) != expectedCatch)
            throw new AssertionError(label);
        checks += 2;
    }
    public static void main(String[] args) {
        // Marker alone, as cause, as suppressed, and behind arbitrary ordinary wrappers.
        for (Kind a : Kind.values()) {
            for (Kind b : Kind.values()) {
                for (Kind c : Kind.values()) {
                    // All children are freshly allocated, so this is a tree.
                    RuntimeException root = new Ordinary();
                    RuntimeException middle = new Ordinary();
                    root.initCause(middle);
                    middle.initCause(make(a));
                    middle.addSuppressed(make(b));
                    root.addSuppressed(make(c));
                    check(root, ordinary(a,false,false)&&ordinary(b,false,false)&&ordinary(c,false,false),
                                ordinary(a,true,false)&&ordinary(b,true,false)&&ordinary(c,true,false),
                                a+"/"+b+"/"+c);
                }
            }
        }
        check(new Terminal(),false,false,"direct terminal");
        GuestErrorValue payload = GuestErrorValue.resultUnwrap(new Object());
        GuestOrdinaryThrow typed = GuestOrdinaryThrow.signal(payload);
        check(typed,true,true,"direct typed");
        if (typed.error() != payload) throw new AssertionError("lost identity");
        SourceBoundaryTrace.record(typed,"sample.atto","f","throw");
        check(typed,true,true,"trace");
        typed.addSuppressed(new Terminal());
        check(typed,false,false,"typed with terminal cleanup");
        Ordinary cycle = new Ordinary(), other = new Ordinary();
        cycle.initCause(other); other.initCause(cycle);
        check(cycle,false,false,"cycle");
        Ordinary alias = new Ordinary(), shared = new Ordinary();
        alias.initCause(shared); alias.addSuppressed(shared);
        check(alias,false,false,"shared identity");
        for (int n : new int[]{63,64,65}) {
            Ordinary chain = new Ordinary();
            Ordinary tail = chain;
            for (int i=1;i<n;i++) {
                Ordinary next = new Ordinary(); tail.initCause(next); tail=next;
            }
            check(chain,n<=64,n<=64,"node budget "+n);
        }
        System.out.println("TRAP_TERMINAL_MARKER_PASS checks="+checks);
    }
}
