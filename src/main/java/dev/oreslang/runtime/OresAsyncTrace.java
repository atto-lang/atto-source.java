package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Logical guest-language async stack metadata.
 *
 * <p>This is deliberately independent from the physical carrier stack. An
 * Oreslang task may suspend, fully unwind the Java/Truffle carrier stack, and
 * later resume on another carrier while retaining the same logical trace.</p>
 *
 * <p>The trace is bounded. Proper tail-await transfer therefore stays
 * constant-space even when a recursive computation performs millions of
 * logical calls. Repeated identical tail transfers are run-length compressed.</p>
 */
public final class OresAsyncTrace {
    private static final int DEFAULT_MAX_EVENTS = 96;
    /** Independent of the general event budget: never discard the last five actor hops. */
    private static final int MAX_ACTOR_VISITS = 16;
    private static final int MAX_ATTACHED_TRACES = 32;
    private static final int MAX_SYMBOL_CHARS = 256;
    private static final int MAX_SOURCE_CHARS = 4096;
    private static final int MAX_GENERATION_CHARS = 256;
    private static final ThreadLocal<Trace> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<InstalledScope> CURRENT_SCOPE = new ThreadLocal<>();

    private OresAsyncTrace() { }

    public enum BoundaryKind {
        CALL,
        AWAIT,
        TAIL_AWAIT,
        ACTOR_MESSAGE,
        TASK_SPAWN,
        SELECT,
        CHANNEL_SEND,
        CHANNEL_RECEIVE,
        STREAM_RESUME,
        GENERATOR_RESUME,
        RPC,
        SUPERVISOR_CONTROL,
        CANCELLATION,
        TIMEOUT,
        CALLBACK_ADAPTER,
        IO_COMPLETION
    }

    public record SourceSite(
            String sourceId,
            int line,
            int column,
            String codeGenerationId) {
        public SourceSite {
            sourceId = sanitizeSourceId(sourceId);
        }

        public static SourceSite unknown(String sourceId, String codeGenerationId) {
            return new SourceSite(sourceId, -1, -1, codeGenerationId);
        }

        public boolean known() {
            return line > 0 && column > 0;
        }
    }

    public record Frame(String symbol, SourceSite site) {
        public Frame {
            if (symbol == null || symbol.isBlank()) symbol = "<anonymous>";
            site = Objects.requireNonNull(site, "site");
        }
    }

    /** An actor-message visit; names and source sites only, never message contents. */
    public record ActorVisit(Frame actor, SourceSite messageSite) {
        public ActorVisit {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(messageSite, "messageSite");
        }
    }

    public sealed interface Event permits CallEvent, AwaitEvent, TailEvent, BoundaryEvent {
        SourceSite site();
    }

    public record CallEvent(Frame caller, Frame callee, SourceSite site)
            implements Event {
        public CallEvent {
            Objects.requireNonNull(caller, "caller");
            Objects.requireNonNull(callee, "callee");
            Objects.requireNonNull(site, "site");
        }
    }

    public record AwaitEvent(Frame frame, SourceSite site)
            implements Event {
        public AwaitEvent {
            Objects.requireNonNull(frame, "frame");
            Objects.requireNonNull(site, "site");
        }
    }

    public record BoundaryEvent(
            BoundaryKind kind,
            Frame frame,
            SourceSite site) implements Event {
        public BoundaryEvent {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(frame, "frame");
            Objects.requireNonNull(site, "site");
        }
    }

    public record TailEvent(
            Frame from,
            Frame to,
            SourceSite site,
            long repetitions) implements Event {
        public TailEvent {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(site, "site");
            if (repetitions <= 0) {
                throw new IllegalArgumentException("tail repetition count must be positive");
            }
        }

        private boolean sameTransition(Frame from, Frame to, SourceSite site) {
            return this.from.equals(from) && this.to.equals(to) && this.site.equals(site);
        }

        private TailEvent incremented() {
            if (repetitions == Long.MAX_VALUE) return this;
            return new TailEvent(from, to, site, repetitions + 1);
        }
    }

    /**
     * Mutable task-local trace. One Ores task/actor turn owns a Trace at a time,
     * so mutation follows the same single-executor lease as guest execution.
     */
    public static final class Trace {
        private final int maxEvents;
        private final ArrayDeque<Event> history;
        private final ArrayDeque<ActorVisit> actorVisits;
        /** An actor is visited only after its callback begins executing. */
        private ActorVisit pendingActorVisit;
        private long elidedActorVisits;
        private final Object identity = new Object();
        private Frame current;
        private long elidedEvents;
        private long revision;
        private Thread leaseOwner;
        private int leaseDepth;

        private Trace(Frame current, int maxEvents) {
            this.current = Objects.requireNonNull(current, "current");
            if (maxEvents <= 0) throw new IllegalArgumentException("maxEvents must be positive");
            this.maxEvents = maxEvents;
            this.history = new ArrayDeque<>(Math.min(maxEvents, 16));
            this.actorVisits = new ArrayDeque<>(MAX_ACTOR_VISITS);
        }

        private Trace(Trace parent, Frame child, SourceSite callSite) {
            this.current = Objects.requireNonNull(child, "child");
            this.maxEvents = parent.maxEvents;
            this.history = new ArrayDeque<>(parent.history);
            this.actorVisits = new ArrayDeque<>(parent.actorVisits);
            this.elidedActorVisits = parent.elidedActorVisits;
            this.elidedEvents = parent.elidedEvents;
            this.revision = parent.revision;
            addBounded(new CallEvent(parent.current, child, callSite));
        }

        /**
         * Fork a task/message continuation without adding a fabricated source call.
         * Each fork has its own mutable event/ring storage and carrier lease.
         */
        public Trace fork() {
            Trace copy = new Trace(current, maxEvents);
            copy.history.addAll(history);
            copy.actorVisits.addAll(actorVisits);
            copy.elidedEvents = elidedEvents;
            copy.elidedActorVisits = elidedActorVisits;
            copy.revision = revision;
            return copy;
        }

        public Frame currentFrame() {
            return current;
        }

        public long elidedEvents() {
            return elidedEvents;
        }

        public int retainedEventCount() {
            return history.size();
        }

        public List<Event> events() {
            return List.copyOf(history);
        }

        public List<ActorVisit> actorVisits() {
            return List.copyOf(actorVisits);
        }

        public long elidedActorVisits() {
            return elidedActorVisits;
        }

        TraceSnapshot snapshot() {
            return new TraceSnapshot(current, List.copyOf(history), elidedEvents,
                    List.copyOf(actorVisits), elidedActorVisits, revision);
        }

        Object identity() {
            return identity;
        }

        private synchronized void acquireLease(Thread owner) {
            Objects.requireNonNull(owner, "owner");
            if (leaseOwner == null) {
                leaseOwner = owner;
                leaseDepth = 1;
                return;
            }
            if (leaseOwner != owner) {
                throw new IllegalStateException(
                        "logical async trace is already executing on another carrier");
            }
            if (leaseDepth == Integer.MAX_VALUE) {
                throw new IllegalStateException("logical async trace lease depth overflow");
            }
            leaseDepth++;
        }

        private synchronized void releaseLease(Thread owner) {
            if (leaseOwner != owner || leaseDepth <= 0) {
                throw new IllegalStateException("logical async trace lease ownership mismatch");
            }
            leaseDepth--;
            if (leaseDepth == 0) leaseOwner = null;
        }

        public Trace child(Frame child, SourceSite callSite) {
            return new Trace(this, child, Objects.requireNonNull(callSite, "callSite"));
        }

        public void awaitAt(SourceSite site) {
            addBounded(new AwaitEvent(current, Objects.requireNonNull(site, "site")));
        }

        public void boundary(BoundaryKind kind, SourceSite site) {
            BoundaryKind actualKind = Objects.requireNonNull(kind, "kind");
            SourceSite actualSite = Objects.requireNonNull(site, "site");
            if (actualKind == BoundaryKind.ACTOR_MESSAGE) {
                // The caller creates this trace before the actor's mailbox admission.
                // Only a successful entry into an actor execution scope establishes
                // a visit. Pending entries are not part of propagated history.
                pendingActorVisit = new ActorVisit(current, actualSite);
            }
            addBounded(new BoundaryEvent(actualKind, current, actualSite));
        }

        private void confirmActorVisit() {
            ActorVisit visit = pendingActorVisit;
            if (visit == null) return;
            pendingActorVisit = null;
            // This ring survives independent async-event elision.
            if (actorVisits.size() >= MAX_ACTOR_VISITS) {
                actorVisits.removeFirst();
                if (elidedActorVisits != Long.MAX_VALUE) elidedActorVisits++;
            }
            actorVisits.addLast(visit);
            bumpRevision();
        }

        public void tailAwait(Frame target, SourceSite site) {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(site, "site");

            Event last = history.peekLast();
            if (last instanceof TailEvent tail && tail.sameTransition(current, target, site)) {
                history.removeLast();
                history.addLast(tail.incremented());
                bumpRevision();
            } else {
                addBounded(new TailEvent(current, target, site, 1));
            }
            current = target;
        }

        private void addBounded(Event event) {
            while (history.size() >= maxEvents) {
                history.removeFirst();
                if (elidedEvents != Long.MAX_VALUE) elidedEvents++;
            }
            history.addLast(event);
            bumpRevision();
        }

        private void bumpRevision() {
            if (revision != Long.MAX_VALUE) revision++;
        }

        public String render() {
            StringBuilder out = new StringBuilder();
            appendFrame(out, "at", current);
            appendActorVisits(out, List.copyOf(actorVisits), elidedActorVisits);
            List<Event> events = new ArrayList<>(history);
            for (int i = events.size() - 1; i >= 0; i--) {
                Event event = events.get(i);
                if (event instanceof AwaitEvent awaited) {
                    appendBoundary(out, "await", awaited.site(), null);
                } else if (event instanceof CallEvent call) {
                    appendFrame(out, "at", callerAtCallSite(call));
                } else if (event instanceof TailEvent tail) {
                    appendBoundary(
                            out,
                            "tail-await",
                            tail.site(),
                            tail.from().symbol() + " -> " + tail.to().symbol()
                                    + (tail.repetitions() == 1
                                            ? ""
                                            : " repeated " + tail.repetitions() + " times"));
                } else if (event instanceof BoundaryEvent boundary) {
                    appendBoundary(
                            out,
                            boundary.kind().name().toLowerCase(Locale.ROOT).replace('_', '-'),
                            boundary.site(),
                            boundary.frame().symbol());
                }
            }
            if (elidedEvents > 0) {
                out.append("\n    ... ")
                        .append(elidedEvents)
                        .append(" older async trace events elided");
            }
            return out.toString();
        }

        public StackTraceElement[] toJavaStackTrace() {
            List<StackTraceElement> result = new ArrayList<>();
            result.add(toStackTraceElement(current.symbol(), current.site()));
            for (var it = actorVisits.descendingIterator(); it.hasNext(); ) {
                ActorVisit visit = it.next();
                result.add(toStackTraceElement("<actor " + visit.actor().symbol() + ">",
                        visit.messageSite()));
            }

            List<Event> events = new ArrayList<>(history);
            for (int i = events.size() - 1; i >= 0; i--) {
                Event event = events.get(i);
                if (event instanceof AwaitEvent awaited) {
                    result.add(toStackTraceElement("<await>", awaited.site()));
                } else if (event instanceof CallEvent call) {
                    result.add(toStackTraceElement(call.caller().symbol(), call.caller().site()));
                } else if (event instanceof TailEvent tail) {
                    String label = "<tail-await "
                            + tail.from().symbol()
                            + " -> "
                            + tail.to().symbol()
                            + (tail.repetitions() == 1 ? "" : " x" + tail.repetitions())
                            + ">";
                    result.add(toStackTraceElement(label, tail.site()));
                } else if (event instanceof BoundaryEvent boundary) {
                    result.add(toStackTraceElement(
                            "<" + boundary.kind().name().toLowerCase(Locale.ROOT).replace('_', '-') + ">",
                            boundary.site()));
                }
            }

            if (elidedEvents > 0) {
                result.add(new StackTraceElement(
                        "oreslang.async",
                        "<" + elidedEvents + " older async events elided>",
                        null,
                        -1));
            }
            return result.toArray(StackTraceElement[]::new);
        }
    }

    public static Trace root(Frame frame) {
        return new Trace(Objects.requireNonNull(frame, "frame"), DEFAULT_MAX_EVENTS);
    }

    public static Trace current() {
        return CURRENT.get();
    }

    /**
     * Capture immutable diagnostic provenance for an escaping host callback.
     *
     * <p>The returned value contains no scheduler, actor, allocation, or guest-entry authority.
     * It may safely cross carrier threads because it snapshots the logical trace rather than
     * installing or retaining the mutable {@link Trace} execution lease.</p>
     */
    public static CallbackSnapshot captureCallback(BoundaryKind boundary) {
        Trace trace = CURRENT.get();
        if (trace == null) return null;
        return new CallbackSnapshot(
                trace,
                Objects.requireNonNull(boundary, "boundary"),
                trace.currentFrame().site());
    }

    public static CallbackSnapshot captureCallback(BoundaryKind boundary, SourceSite site) {
        Trace trace = CURRENT.get();
        if (trace == null) return null;
        return new CallbackSnapshot(
                trace,
                Objects.requireNonNull(boundary, "boundary"),
                Objects.requireNonNull(site, "site"));
    }

    public static Trace childOfCurrent(Frame frame, SourceSite callSite) {
        Trace parent = CURRENT.get();
        if (parent == null) return root(frame);
        return parent.child(frame, callSite);
    }

    public static Scope install(Trace trace) {
        Trace installed = Objects.requireNonNull(trace, "trace");
        Thread owner = Thread.currentThread();
        installed.acquireLease(owner);
        // Confirm a runtime actor visit only on actual entry into its turn.
        // Reinstalling the same suspended turn never adds duplicate visits.
        installed.confirmActorVisit();

        Trace prior = CURRENT.get();
        InstalledScope priorScope = CURRENT_SCOPE.get();
        InstalledScope scope =
                new InstalledScope(owner, prior, priorScope, installed);
        CURRENT.set(installed);
        CURRENT_SCOPE.set(scope);
        return scope;
    }

    public static Throwable attachGuest(Throwable failure, Trace trace) {
        Objects.requireNonNull(failure, "failure");
        if (isHostFatal(failure)) return failure;
        if (trace == null) return failure;

        synchronized (failure) {
            for (Throwable suppressed : failure.getSuppressed()) {
                if (suppressed instanceof LogicalGuestStackTrace) return failure;
            }
            failure.addSuppressed(new LogicalGuestStackTrace(trace.snapshot()));
        }
        return failure;
    }

    public static Throwable attach(Throwable failure, Trace trace) {
        Objects.requireNonNull(failure, "failure");
        if (isHostFatal(failure)) return failure;
        if (trace == null) return failure;

        /*
         * A failure may cross arbitrarily many awaiters. Bounding each Trace is
         * not enough if every boundary adds another suppressed exception, so
         * bound the number of retained causal traces as well. Synchronizing on
         * the Throwable also makes shared-Future fan-out deterministic when
         * several waiters observe the same failure concurrently.
         */
        synchronized (failure) {
            int attached = 0;
            LogicalAsyncTraceElision elision = null;
            for (Throwable suppressed : failure.getSuppressed()) {
                if (suppressed instanceof LogicalAsyncStackTrace logical) {
                    if (logical.matches(trace)) return failure;
                    attached++;
                } else if (suppressed instanceof LogicalAsyncTraceElision marker) {
                    elision = marker;
                }
            }

            if (attached < MAX_ATTACHED_TRACES) {
                failure.addSuppressed(new LogicalAsyncStackTrace(trace));
            } else if (elision == null) {
                failure.addSuppressed(new LogicalAsyncTraceElision());
            } else {
                elision.increment();
            }
        }
        return failure;
    }

    /**
     * Attach immutable callback provenance without acquiring or installing the source Trace lease.
     */
    public static Throwable attach(Throwable failure, CallbackSnapshot callback) {
        Objects.requireNonNull(failure, "failure");
        if (isHostFatal(failure)) return failure;
        if (callback == null) return failure;

        synchronized (failure) {
            int attached = 0;
            LogicalAsyncTraceElision elision = null;
            for (Throwable suppressed : failure.getSuppressed()) {
                if (suppressed instanceof LogicalAsyncStackTrace logical) {
                    if (logical.matches(callback)) return failure;
                    attached++;
                } else if (suppressed instanceof LogicalAsyncTraceElision marker) {
                    elision = marker;
                }
            }

            if (attached < MAX_ATTACHED_TRACES) {
                failure.addSuppressed(new LogicalAsyncStackTrace(callback));
            } else if (elision == null) {
                failure.addSuppressed(new LogicalAsyncTraceElision());
            } else {
                elision.increment();
            }
        }
        return failure;
    }

    static record TraceSnapshot(
            Frame currentFrame,
            List<Event> events,
            long elidedEvents,
            List<ActorVisit> actorVisits,
            long elidedActorVisits,
            long revision) {
        TraceSnapshot {
            currentFrame = Objects.requireNonNull(currentFrame, "currentFrame");
            events = List.copyOf(events);
            actorVisits = List.copyOf(actorVisits);
            if (elidedActorVisits < 0) {
                throw new IllegalArgumentException("elidedActorVisits must be non-negative");
            }
            if (elidedEvents < 0) {
                throw new IllegalArgumentException("elidedEvents must be non-negative");
            }
            if (revision < 0) {
                throw new IllegalArgumentException("revision must be non-negative");
            }
        }
    }

    /**
     * Immutable, authority-free callback trace evidence.
     *
     * <p>The callback boundary is appended to a bounded copy of the logical event history. The
     * mutable {@link Trace} itself is deliberately not retained, so a producer thread cannot
     * acquire its single-carrier execution lease merely to preserve diagnostics.</p>
     */
    public static final class CallbackSnapshot {
        private final Object traceIdentity;
        private final TraceSnapshot snapshot;
        private final BoundaryKind boundary;
        private final SourceSite boundarySite;

        private CallbackSnapshot(Trace trace, BoundaryKind boundary, SourceSite boundarySite) {
            Trace actual = Objects.requireNonNull(trace, "trace");
            this.traceIdentity = actual.identity();
            this.boundary = Objects.requireNonNull(boundary, "boundary");
            this.boundarySite = Objects.requireNonNull(boundarySite, "boundarySite");

            TraceSnapshot base = actual.snapshot();
            ArrayList<Event> events = new ArrayList<>(base.events());
            long elided = base.elidedEvents();
            while (events.size() >= DEFAULT_MAX_EVENTS) {
                events.removeFirst();
                if (elided != Long.MAX_VALUE) elided++;
            }
            events.add(new BoundaryEvent(boundary, base.currentFrame(), boundarySite));
            this.snapshot = new TraceSnapshot(
                    base.currentFrame(),
                    events,
                    elided,
                    base.revision());
        }

        public BoundaryKind boundary() {
            return boundary;
        }

        public SourceSite boundarySite() {
            return boundarySite;
        }

        public String logicalTrace() {
            return renderSnapshot(snapshot);
        }

        public StackTraceElement[] toJavaStackTrace() {
            return javaStackSnapshot(snapshot);
        }
    }

    private static String renderSnapshot(TraceSnapshot trace) {
        StringBuilder out = new StringBuilder();
        appendFrame(out, "at", trace.currentFrame());
        appendActorVisits(out, trace.actorVisits(), trace.elidedActorVisits());
        List<Event> events = trace.events();
        for (int i = events.size() - 1; i >= 0; i--) {
            Event event = events.get(i);
            if (event instanceof AwaitEvent awaited) {
                appendBoundary(out, "await", awaited.site(), null);
            } else if (event instanceof CallEvent call) {
                appendFrame(out, "at", callerAtCallSite(call));
            } else if (event instanceof TailEvent tail) {
                appendBoundary(
                        out,
                        "tail-await",
                        tail.site(),
                        tail.from().symbol() + " -> " + tail.to().symbol()
                                + (tail.repetitions() == 1
                                        ? ""
                                        : " repeated " + tail.repetitions() + " times"));
            } else if (event instanceof BoundaryEvent boundary) {
                appendBoundary(
                        out,
                        boundary.kind().name().toLowerCase(Locale.ROOT).replace('_', '-'),
                        boundary.site(),
                        boundary.frame().symbol());
            }
        }
        if (trace.elidedEvents() > 0) {
            out.append("\n    ... ")
                    .append(trace.elidedEvents())
                    .append(" older async trace events elided");
        }
        return out.toString();
    }

    private static StackTraceElement[] javaStackSnapshot(TraceSnapshot trace) {
        List<StackTraceElement> result = new ArrayList<>();
        result.add(toStackTraceElement(
                trace.currentFrame().symbol(),
                trace.currentFrame().site()));
        for (int i = trace.actorVisits().size() - 1; i >= 0; i--) {
            ActorVisit visit = trace.actorVisits().get(i);
            result.add(toStackTraceElement("<actor " + visit.actor().symbol() + ">",
                    visit.messageSite()));
        }
        List<Event> events = trace.events();
        for (int i = events.size() - 1; i >= 0; i--) {
            Event event = events.get(i);
            if (event instanceof AwaitEvent awaited) {
                result.add(toStackTraceElement("<await>", awaited.site()));
            } else if (event instanceof CallEvent call) {
                result.add(toStackTraceElement(
                        call.caller().symbol(),
                        call.site()));
            } else if (event instanceof TailEvent tail) {
                String label = "<tail-await "
                        + tail.from().symbol()
                        + " -> "
                        + tail.to().symbol()
                        + (tail.repetitions() == 1
                                ? ""
                                : " x" + tail.repetitions())
                        + ">";
                result.add(toStackTraceElement(label, tail.site()));
            } else if (event instanceof BoundaryEvent boundary) {
                result.add(toStackTraceElement(
                        "<" + boundary.kind().name().toLowerCase(Locale.ROOT).replace('_', '-') + ">",
                        boundary.site()));
            }
        }
        if (trace.elidedEvents() > 0) {
            result.add(new StackTraceElement(
                    "oreslang.async",
                    "<" + trace.elidedEvents() + " older async events elided>",
                    null,
                    -1));
        }
        return result.toArray(StackTraceElement[]::new);
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static final class InstalledScope implements Scope {
        private final Thread owner;
        private final Trace prior;
        private final InstalledScope priorScope;
        private final Trace installed;
        private boolean closed;

        private InstalledScope(
                Thread owner,
                Trace prior,
                InstalledScope priorScope,
                Trace installed) {
            this.owner = owner;
            this.prior = prior;
            this.priorScope = priorScope;
            this.installed = installed;
        }

        @Override
        public void close() {
            if (closed) return;
            if (Thread.currentThread() != owner) {
                throw new IllegalStateException(
                        "async trace scope must close on the carrier thread that installed it");
            }
            if (CURRENT_SCOPE.get() != this || CURRENT.get() != installed) {
                throw new IllegalStateException(
                        "async trace scopes must close in strict LIFO order");
            }

            if (prior == null) CURRENT.remove();
            else CURRENT.set(prior);
            if (priorScope == null) CURRENT_SCOPE.remove();
            else CURRENT_SCOPE.set(priorScope);
            installed.releaseLease(owner);
            closed = true;
        }
    }

    /**
     * One immutable deepest guest-language call stack for a synchronous failure.
     *
     * <p>Outer synchronous frames do not attach another copy because the deepest
     * snapshot already contains their call events. If the same failure later
     * crosses an await, asynchronous causal snapshots are attached separately.</p>
     */
    public static final class LogicalGuestStackTrace extends RuntimeException {
        private final TraceSnapshot snapshot;
        private final String logicalTrace;

        private LogicalGuestStackTrace(TraceSnapshot snapshot) {
            super("Oreslang logical guest stack\n" + renderSnapshot(snapshot),
                    null,
                    false,
                    true);
            this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
            this.logicalTrace = renderSnapshot(snapshot);
            setStackTrace(javaStackSnapshot(snapshot));
        }

        public String logicalTrace() {
            return logicalTrace;
        }

        TraceSnapshot snapshot() {
            return snapshot;
        }
    }

    /**
     * A suppressed diagnostic exception preserves the original failure type
     * while making the logical Oreslang async stack visible to ordinary Java,
     * Polyglot, Native Image, logs, and test tooling.
     */
    public static final class LogicalAsyncStackTrace extends RuntimeException {
        private final Object traceIdentity;
        private final long traceRevision;
        private final BoundaryKind callbackBoundary;
        private final SourceSite callbackBoundarySite;
        private final TraceSnapshot snapshot;
        private final String logicalTrace;
        private final long elidedEvents;

        private LogicalAsyncStackTrace(Trace trace) {
            this(
                    Objects.requireNonNull(trace, "trace").identity(),
                    trace.snapshot(),
                    null,
                    null);
        }

        private LogicalAsyncStackTrace(CallbackSnapshot callback) {
            this(
                    Objects.requireNonNull(callback, "callback").traceIdentity,
                    callback.snapshot,
                    callback.boundary,
                    callback.boundarySite);
        }

        private LogicalAsyncStackTrace(
                Object traceIdentity,
                TraceSnapshot snapshot,
                BoundaryKind callbackBoundary,
                SourceSite callbackBoundarySite) {
            super("Oreslang logical async stack\n" + renderSnapshot(snapshot),
                    null,
                    false,
                    true);
            this.traceIdentity = Objects.requireNonNull(traceIdentity, "traceIdentity");
            this.traceRevision = snapshot.revision();
            this.callbackBoundary = callbackBoundary;
            this.callbackBoundarySite = callbackBoundarySite;
            this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
            this.logicalTrace = renderSnapshot(snapshot);
            this.elidedEvents = snapshot.elidedEvents();
            setStackTrace(javaStackSnapshot(snapshot));
        }

        private boolean matches(Trace trace) {
            return callbackBoundary == null
                    && traceIdentity == trace.identity()
                    && traceRevision == trace.revision();
        }

        private boolean matches(CallbackSnapshot callback) {
            return traceIdentity == callback.traceIdentity
                    && traceRevision == callback.snapshot.revision()
                    && callbackBoundary == callback.boundary
                    && Objects.equals(callbackBoundarySite, callback.boundarySite);
        }

        public String logicalTrace() {
            return logicalTrace;
        }

        public long elidedEvents() {
            return elidedEvents;
        }

        /** Immutable failure-time view used by the canonical diagnostic renderer. */
        TraceSnapshot snapshot() {
            return snapshot;
        }
    }

    /**
     * Compact marker used once the per-failure causal-trace budget is full.
     * The counter is deliberately saturating so diagnostics cannot wrap after
     * pathological runtimes.
     */
    public static final class LogicalAsyncTraceElision extends RuntimeException {
        private long elidedTraces = 1;

        private LogicalAsyncTraceElision() {
            super(null, null, false, false);
        }

        private synchronized void increment() {
            if (elidedTraces != Long.MAX_VALUE) elidedTraces++;
        }

        public synchronized long elidedTraces() {
            return elidedTraces;
        }

        @Override
        public synchronized String getMessage() {
            return elidedTraces + " additional Oreslang logical async trace(s) elided";
        }
    }

    private static boolean isHostFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    private static Frame callerAtCallSite(CallEvent call) {
        return new Frame(call.caller().symbol(), call.site());
    }

    private static StackTraceElement toStackTraceElement(String symbol, SourceSite site) {
        String generation = site.codeGenerationId();
        String safeGeneration = safeText(generation, MAX_GENERATION_CHARS);
        String className = safeGeneration.isBlank()
                ? "oreslang.async"
                : "oreslang.async[" + safeGeneration + "]";
        return new StackTraceElement(
                className,
                safeText(symbol, MAX_SYMBOL_CHARS),
                safeText(site.sourceId(), MAX_SOURCE_CHARS),
                site.line() > 0 ? site.line() : -1);
    }


    /**
     * Source identifiers are untrusted diagnostic labels, not filesystem or
     * remote-source access capabilities. Bound input work before URI parsing,
     * strip credentials/absolute path prefixes, and preserve useful relative
     * source paths only.
     */
    private static String sanitizeSourceId(String sourceId) {
        if (sourceId == null || sourceId.isEmpty()) return "<unknown>";
        // Enforce the bound *before* isBlank/indexOf/substrings so an error
        // carrying a giant private URI cannot exhaust the diagnostic path.
        if (sourceId.length() > MAX_SOURCE_CHARS) return "<source-id-too-long>";
        if (sourceId.isBlank()) return "<unknown>";

        String value = sourceId;
        int scheme = value.indexOf("://");
        if (scheme >= 0) {
            int slash = value.indexOf('/', scheme + 3);
            if (slash < 0) return "<remote-source>";
            // Do not expose scheme, host, userinfo, private directories or
            // authenticated source-server query metadata to actor traces.
            value = value.substring(slash + 1);
            value = value.substring(Math.max(value.lastIndexOf('/'),
                    value.lastIndexOf('\\')) + 1);
        } else if (value.startsWith("/") || value.startsWith("\\")
                || value.startsWith("file:") || value.startsWith("jar:")
                || (value.length() >= 3 && Character.isLetter(value.charAt(0))
                        && value.charAt(1) == ':'
                        && (value.charAt(2) == '/' || value.charAt(2) == '\\'))) {
            int leafStart = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
            if (leafStart < 0) return "<unknown>";
            value = value.substring(leafStart + 1);
        }

        int query = value.indexOf('?');
        int fragment = value.indexOf('#');
        int cut = -1;
        if (query >= 0) cut = query;
        if (fragment >= 0 && (cut < 0 || fragment < cut)) cut = fragment;
        if (cut >= 0) value = value.substring(0, cut);
        return value.isBlank() ? "<unknown>" : value;
    }

    private static String safeText(String value, int maxChars) {
        if (value == null || value.isEmpty()) return "";
        int end = Math.min(value.length(), maxChars);
        StringBuilder out = new StringBuilder(Math.min(end + 16, maxChars + 32));
        for (int i = 0; i < end; i++) {
            char ch = value.charAt(i);
            if (ch == '\n') out.append("\\n");
            else if (ch == '\r') out.append("\\r");
            else if (ch == '\t') out.append("\\t");
            else if (Character.isISOControl(ch)
                    || Character.isSurrogate(ch)
                    || isBidiControl(ch)
                    || ch == '\u2028'
                    || ch == '\u2029') {
                appendUnicodeEscape(out, ch);
            } else {
                out.append(ch);
            }
        }
        if (value.length() > maxChars) out.append('…');
        return out.toString();
    }

    private static boolean isBidiControl(char ch) {
        return ch == '\u061c'
                || (ch >= '\u200e' && ch <= '\u200f')
                || (ch >= '\u202a' && ch <= '\u202e')
                || (ch >= '\u2066' && ch <= '\u2069');
    }

    private static void appendUnicodeEscape(StringBuilder out, char ch) {
        out.append("\\u");
        String hex = Integer.toHexString(ch);
        for (int pad = hex.length(); pad < 4; pad++) out.append('0');
        out.append(hex);
    }

    private static void appendActorVisits(
            StringBuilder out, List<ActorVisit> visits, long elided) {
        if (visits.isEmpty() && elided == 0) return;
        out.append("\n  Actor causality (newest first):");
        for (int i = visits.size() - 1; i >= 0; i--) {
            ActorVisit visit = visits.get(i);
            out.append("\n    actor ").append(visits.size() - i).append(": ")
                    .append(safeText(visit.actor().symbol(), MAX_SYMBOL_CHARS));
            appendSite(out, visit.messageSite());
        }
        if (elided > 0) {
            out.append("\n    ... ").append(elided).append(" older actor visits elided");
        }
    }

    private static void appendFrame(StringBuilder out, String prefix, Frame frame) {
        out.append("\n    ").append(prefix).append(' ')
                .append(safeText(frame.symbol(), MAX_SYMBOL_CHARS));
        appendSite(out, frame.site());
    }

    private static void appendBoundary(
            StringBuilder out,
            String kind,
            SourceSite site,
            String detail) {
        out.append("\n    --- ").append(safeText(kind, MAX_SYMBOL_CHARS));
        if (detail != null && !detail.isBlank()) {
            out.append(' ').append(safeText(detail, MAX_SOURCE_CHARS));
        }
        appendSite(out, site);
        out.append(" ---");
    }

    private static void appendSite(StringBuilder out, SourceSite site) {
        out.append(" (").append(safeText(site.sourceId(), MAX_SOURCE_CHARS));
        if (site.line() > 0) {
            out.append(':').append(site.line());
            if (site.column() > 0) out.append(':').append(site.column());
        }
        if (site.codeGenerationId() != null && !site.codeGenerationId().isBlank()) {
            out.append(" @gen=")
                    .append(safeText(site.codeGenerationId(), MAX_GENERATION_CHARS));
        }
        out.append(')');
    }
}
