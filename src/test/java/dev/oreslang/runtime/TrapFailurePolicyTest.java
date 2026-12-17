package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

final class TrapFailurePolicyTest {
    private static final class GuestPanic extends RuntimeException { }

    @Test void onlyAuthenticatedGuestFaultsMayBeTrapped() {
        // Ordinary JDK exceptions do not provide compiler-issued provenance.
        // This intentionally fails closed until each built-in error emitter
        // uses a trusted guest-effect carrier instead of mutable stack traces.
        assertFalse(TrapFailurePolicy.isTrappable(
                new IllegalStateException("Assert.equal: values are not equal"), GuestPanic.class));
        assertFalse(TrapFailurePolicy.isTrappable(
                new CompletionException(new IllegalArgumentException("ordinary guest error")),
                GuestPanic.class));
        GuestControlSignal.Throw forged = new GuestControlSignal.Throw("host throw");
        assertFalse(forged.compilerIssued());
        assertFalse(TrapFailurePolicy.isTrappable(forged, GuestPanic.class));
        assertFalse(TrapFailurePolicy.isGuestCatchable(forged, GuestPanic.class));
    }

    @Test void unclassifiedHostRuntimeFailuresFailClosed() {
        assertFalse(TrapFailurePolicy.isTrappable(
                new RuntimeException("unclassified host failure"), GuestPanic.class));
        assertFalse(TrapFailurePolicy.isGuestCatchable(
                new RuntimeException("unclassified host failure"), GuestPanic.class));

        IllegalArgumentException foreign = new IllegalArgumentException("foreign failure");
        foreign.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("vendor.client.HttpClient", "request", "HttpClient.java", 42)
        });
        assertFalse(TrapFailurePolicy.isTrappable(foreign, GuestPanic.class));
    }

    @Test void directTerminalFailuresCannotBecomeNone() {
        for (RuntimeException terminal : new RuntimeException[]{
                new SecurityException("denied"),
                new CancellationException("cancelled"),
                new RejectedExecutionException("scheduler closed"),
                new GuestPanic(),
                new GuestControlSignal.Raise("escape"),
                new GuestControlSignal.Panic("invariant")
        }) {
            assertFalse(TrapFailurePolicy.isTrappable(terminal, GuestPanic.class),
                    terminal::toString);
        }
    }

    @Test void nestedSchedulerControlFailuresCannotBecomeNone() {
        for (Throwable terminal : new Throwable[]{
                new SecurityException("denied"),
                new CancellationException("cancelled"),
                new InterruptedException("interrupted"),
                new TimeoutException("deadline"),
                new RejectedExecutionException("refused"),
                new AssertionError("runtime invariant violated"),
                new GuestPanic()
        }) {
            RuntimeException wrapped = new CompletionException(
                    new IllegalStateException("future failed", terminal));
            assertFalse(TrapFailurePolicy.isTrappable(wrapped, GuestPanic.class),
                    terminal::toString);
        }
    }

    @Test void cleanupSuppressedControlFailureIsNotSwallowed() {
        IllegalStateException failure = new IllegalStateException("ordinary failure");
        failure.addSuppressed(new CompletionException(
                new SecurityException("permission denied during cleanup")));
        assertFalse(TrapFailurePolicy.isTrappable(failure, GuestPanic.class));
    }

    @Test void cyclesAndExcessiveDepthFailClosed() {
        IllegalStateException a = new IllegalStateException("a");
        IllegalStateException b = new IllegalStateException("b");
        a.initCause(b);
        b.initCause(a);
        assertFalse(TrapFailurePolicy.isTrappable(a, GuestPanic.class));

        RuntimeException chain = new IllegalStateException("root");
        for (int index = 0; index < 65; index++) {
            chain = new IllegalStateException("wrapper " + index, chain);
        }
        assertFalse(TrapFailurePolicy.isTrappable(chain, GuestPanic.class));
    }

    @Test void explicitGuestCatchCanRecoverDenialButNotRuntimeTimeout() {
        assertTrue(TrapFailurePolicy.isGuestCatchable(
                new SecurityException("denied"), GuestPanic.class));
        assertTrue(TrapFailurePolicy.isGuestCatchable(
                new CompletionException(new SecurityException("wrapped denial")),
                GuestPanic.class));
        assertFalse(TrapFailurePolicy.isGuestCatchable(
                new CompletionException(new TimeoutException("runtime deadline")),
                GuestPanic.class));
        assertFalse(TrapFailurePolicy.isTrappable(
                new CompletionException(new SecurityException("wrapped denial")),
                GuestPanic.class));
    }

    @Test void explicitGuestCatchCannotConsumeSchedulerControl() {
        for (Throwable control : new Throwable[]{
                new CancellationException("cancelled"),
                new RejectedExecutionException("scheduler closed"),
                new InterruptedException("interrupted"),
                new TimeoutException("runtime deadline"),
                new AssertionError("host failure"),
                new GuestPanic(),
                new GuestControlSignal.Raise("escape"),
                new GuestControlSignal.Panic("invariant")
        }) {
            assertFalse(TrapFailurePolicy.isGuestCatchable(
                    new CompletionException(control), GuestPanic.class),
                    control::toString);
        }
    }

    @Test void excessivelyWideSuppressedGraphsFailClosed() {
        RuntimeException failure = new IllegalStateException("root");
        for (int index = 0; index < 65; index++) {
            failure.addSuppressed(new IllegalStateException("cleanup " + index));
        }
        assertFalse(TrapFailurePolicy.isTrappable(failure, GuestPanic.class));
    }

    @Test void sourceLocationsDoNotUseTheOperationalFailureBudget() {
        var failure = new GuestControlSignal.Throw("ordinary error");
        for (int i = 0; i < 64; i++) {
            SourceBoundaryTrace.record(failure, "test.atto", "call", "await");
        }
        var wrapped = new CompletionException(failure);
        assertTrue(TrapFailurePolicy.isTrappable(wrapped, GuestPanic.class));
        assertTrue(TrapFailurePolicy.isGuestCatchable(wrapped, GuestPanic.class));
        failure.addSuppressed(new CancellationException("terminal cleanup"));
        assertFalse(TrapFailurePolicy.isTrappable(wrapped, GuestPanic.class));
        assertFalse(TrapFailurePolicy.isGuestCatchable(wrapped, GuestPanic.class));
    }

    @Test void hostAccessorOverridesAreNeverInvoked() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var forged = new IllegalStateException("host wrapper") {
            @Override public synchronized Throwable getCause() {
                calls.incrementAndGet();
                return new GuestControlSignal.Throw("forged");
            }

            @Override public StackTraceElement[] getStackTrace() {
                calls.incrementAndGet();
                return super.getStackTrace();
            }
        };
        var wrapped = new CompletionException(forged);
        assertFalse(TrapFailurePolicy.isTrappable(wrapped, GuestPanic.class));
        assertFalse(TrapFailurePolicy.isGuestCatchable(wrapped, GuestPanic.class));
        assertNull(TrapFailurePolicy.findTrustedCause(wrapped, GuestControlSignal.class));
        assertEquals(0, calls.get());
    }
}
