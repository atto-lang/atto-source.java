import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Bounded trace reference; plans and postconditions are assumed, not proved. */
public final class VerifyUnwindObligations {
    enum Status { MODEL_VALID, REJECTED, UNKNOWN }
    enum Signal { NORMAL, THROW, RAISE, PANIC, CANCEL, HOST_FATAL }
    enum Action { DELEGATE, RESOLVE, FAIL }
    record Outcome(Signal signal, long occurrence) {
        Outcome {
            Objects.requireNonNull(signal);
            if (occurrence < 0 || (signal == Signal.NORMAL) != (occurrence == 0))
                throw new IllegalArgumentException("invalid outcome identity");
        }
    }
    record Cleanup(VerifyExceptionRoutes.Key key, VerifyExceptionRoutes.Evidence registered) {}
    record Event(VerifyExceptionRoutes.Key key, Outcome outcome) {}
    record Unwind(Status status, Outcome pending) {}
    record Step(VerifyExceptionRoutes.Key handler, Action action,
                VerifyExceptionRoutes.Evidence postcondition, Outcome failure) {}
    enum Recovery { RESOLVED_MODEL, DELEGATED_OUT, REROUTE_REQUIRED, REJECTED, UNKNOWN }
    static final Outcome NORMAL = new Outcome(Signal.NORMAL, 0);
    static final int LIMIT = 64;

    // Plan is in registration order for the scopes actually exited, supplied
    // by a trusted hypothetical CFG producer. No host-fatal cleanup promise.
    static Unwind verifyCleanup(Outcome initial, List<Cleanup> plan,
                                List<Event> trace, boolean complete) {
        Objects.requireNonNull(initial);
        if (!complete || plan.size() > LIMIT || trace.size() > LIMIT
                || initial.signal() == Signal.HOST_FATAL)
            return new Unwind(Status.UNKNOWN, initial);
        plan = List.copyOf(plan);
        trace = List.copyOf(trace);
        Set<VerifyExceptionRoutes.Key> keys = new HashSet<>();
        for (Cleanup entry : plan) {
            if (entry.key() == null || entry.registered() == null || !keys.add(entry.key()))
                return new Unwind(Status.REJECTED, initial);
            if (entry.registered() == VerifyExceptionRoutes.Evidence.UNKNOWN)
                return new Unwind(Status.UNKNOWN, initial);
        }
        Outcome pending = initial;
        Set<Long> occurrences = new HashSet<>();
        if (initial.occurrence() != 0) occurrences.add(initial.occurrence());
        int cursor = 0;
        for (int i = plan.size() - 1; i >= 0; i--) {
            Cleanup entry = plan.get(i);
            if (entry.registered() == VerifyExceptionRoutes.Evidence.NO) continue;
            if (cursor >= trace.size()) return new Unwind(Status.REJECTED, pending);
            Event event = trace.get(cursor++);
            if (!entry.key().equals(event.key()) || event.outcome() == null)
                return new Unwind(Status.REJECTED, pending);
            Outcome outcome = event.outcome();
            if (outcome.occurrence() != 0 && !occurrences.add(outcome.occurrence()))
                return new Unwind(Status.REJECTED, pending);
            if (outcome.signal() == Signal.HOST_FATAL)
                return new Unwind(Status.UNKNOWN, outcome);
            // Equal priority preserves the original occurrence. A stronger
            // signal changes routing and must never be masked by a fallback.
            if (outcome.signal().ordinal() > pending.signal().ordinal()) pending = outcome;
        }
        return new Unwind(cursor == trace.size() ? Status.MODEL_VALID : Status.REJECTED, pending);
    }

    // Verify a recovery transcript only after a valid cleanup witness for the
    // selected boundary. A changed pending signal needs a fresh CFG route.
    // Caller supplies the post-unwind, inner-first handler snapshot; no claim
    // that this model authenticates dynamic context or registration lifetime.
    static Recovery verifyRecovery(VerifyExceptionRoutes.Failure origin,
            Outcome initial, List<Cleanup> plan, List<Event> trace,
            List<VerifyExceptionRoutes.Handler> handlers,
            List<Step> steps, boolean complete) {
        if (!complete || handlers.size() > LIMIT || steps.size() > LIMIT) return Recovery.UNKNOWN;
        trace = List.copyOf(trace);
        Unwind unwind = verifyCleanup(initial, plan, trace, complete);
        if (unwind.status() == Status.UNKNOWN) return Recovery.UNKNOWN;
        if (unwind.status() != Status.MODEL_VALID) return Recovery.REJECTED;
        if (!initial.equals(unwind.pending())) return Recovery.REROUTE_REQUIRED;
        if ((origin.channel() != VerifyExceptionRoutes.Channel.THROW || initial.signal() != Signal.THROW)
                && (origin.channel() != VerifyExceptionRoutes.Channel.RAISE || initial.signal() != Signal.RAISE))
            return Recovery.REJECTED;
        var remaining = new ArrayList<>(List.copyOf(handlers));
        steps = List.copyOf(steps);
        for (int i = 0; i <= steps.size(); i++) {
            var route = VerifyExceptionRoutes.next(origin, remaining, VerifyExceptionRoutes.Boundary.ROOT, true);
            if (route.destination() == VerifyExceptionRoutes.Destination.UNKNOWN) return Recovery.UNKNOWN;
            if (route.destination() == VerifyExceptionRoutes.Destination.ROOT_FAILURE)
                return i == steps.size() ? Recovery.DELEGATED_OUT : Recovery.REJECTED;
            if (route.destination() != VerifyExceptionRoutes.Destination.RECOVER_CANDIDATE
                    || i == steps.size()) return Recovery.REJECTED;
            Step step = steps.get(i);
            if (!route.handler().equals(step.handler()) || step.action() == null)
                return Recovery.REJECTED;
            // Retirement precedes any callback outcome. No cursor replay.
            remaining.removeIf(h -> h.key().equals(step.handler()));
            boolean last = i + 1 == steps.size();
            switch (step.action()) {
                case DELEGATE -> {
                    if (step.failure() != null || step.postcondition() != null) return Recovery.REJECTED;
                }
                case RESOLVE -> {
                    if (!last || step.failure() != null || step.postcondition() == null
                            || step.postcondition() == VerifyExceptionRoutes.Evidence.NO) return Recovery.REJECTED;
                    return step.postcondition() == VerifyExceptionRoutes.Evidence.YES
                            ? Recovery.RESOLVED_MODEL : Recovery.UNKNOWN;
                }
                case FAIL -> {
                    if (!last || step.postcondition() != null || step.failure() == null
                            || step.failure().signal() == Signal.NORMAL
                            || step.failure().occurrence() == initial.occurrence()
                            || trace.stream().anyMatch(e -> e.outcome().occurrence() == step.failure().occurrence()))
                        return Recovery.REJECTED;
                    return Recovery.REROUTE_REQUIRED;
                }
            }
        }
        throw new AssertionError("unreachable");
    }

    static void require(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
    static VerifyExceptionRoutes.Key key(int n) { return new VerifyExceptionRoutes.Key(1, n); }
    static VerifyExceptionRoutes.Handler recover(int n) {
        return new VerifyExceptionRoutes.Handler(key(n), VerifyExceptionRoutes.Kind.RECOVER,
                VerifyExceptionRoutes.Evidence.YES, VerifyExceptionRoutes.Evidence.YES);
    }
    static Outcome outcome(int rank, int occurrence) {
        return rank == 0 ? NORMAL : new Outcome(Signal.values()[rank], occurrence);
    }
    public static void main(String[] args) {
        require(args.length == 0, "no args");
        var yes = VerifyExceptionRoutes.Evidence.YES;
        var no = VerifyExceptionRoutes.Evidence.NO;
        var unknown = VerifyExceptionRoutes.Evidence.UNKNOWN;
        int cases = 0;
        for (int mask = 0; mask < 8; mask++) {
            List<Cleanup> plan = new ArrayList<>();
            for (int i = 0; i < 3; i++) plan.add(new Cleanup(key(i + 1), (mask & (1 << i)) != 0 ? yes : no));
            for (int a = 0; a < 5; a++) for (int b = 0; b < 5; b++)
                for (int c = 0; c < 5; c++) for (int d = 0; d < 5; d++) {
                    Outcome initial = outcome(a, 1);
                    List<Event> trace = new ArrayList<>();
                    int[] ranks = {b, c, d};
                    for (int i = 2; i >= 0; i--) if ((mask & (1 << i)) != 0)
                        trace.add(new Event(key(i + 1), outcome(ranks[i], i + 2)));
                    // Independent oracle: stable sort by maximum priority,
                    // original then LIFO sequence for equal priorities.
                    List<Outcome> candidates = new ArrayList<>();
                    candidates.add(initial);
                    trace.forEach(e -> candidates.add(e.outcome()));
                    candidates.sort(java.util.Comparator.comparingInt((Outcome o) -> o.signal().ordinal()).reversed());
                    Unwind got = verifyCleanup(initial, plan, trace, true);
                    require(got.equals(new Unwind(Status.MODEL_VALID, candidates.getFirst())), "cleanup oracle");
                    cases++;
                }
        }
        Outcome thrown = outcome(1, 10);
        var plan = List.of(new Cleanup(key(1), yes), new Cleanup(key(2), yes));
        var trace = List.of(new Event(key(2), NORMAL), new Event(key(1), NORMAL));
        require(verifyCleanup(thrown, plan, trace.reversed(), true).status() == Status.REJECTED, "wrong order");
        require(verifyCleanup(thrown, plan, trace.subList(0, 1), true).status() == Status.REJECTED, "missing cleanup");
        require(verifyCleanup(thrown, plan, List.of(trace.getFirst(), trace.getFirst()), true).status() == Status.REJECTED, "duplicate cleanup");
        require(verifyCleanup(thrown, plan, trace, false).status() == Status.UNKNOWN, "incomplete plan");
        require(verifyCleanup(thrown, List.of(new Cleanup(key(1), unknown)), List.of(), true).status() == Status.UNKNOWN, "unknown registration");
        require(verifyCleanup(thrown, List.of(new Cleanup(key(1), no)), List.of(trace.getLast()), true).status() == Status.REJECTED, "inactive cleanup");
        require(verifyCleanup(thrown, plan, List.of(new Event(key(2), thrown), trace.getLast()), true).status() == Status.REJECTED, "replayed failure occurrence");
        require(verifyCleanup(thrown, plan, List.of(new Event(key(2), outcome(5, 11))), true).status() == Status.UNKNOWN, "fatal cleanup no completion promise");
        var f = new VerifyExceptionRoutes.Failure(key(9), VerifyExceptionRoutes.Channel.THROW);
        var chain = List.of(recover(2), recover(1));
        var delegate = new Step(key(2), Action.DELEGATE, null, null);
        var resolve = new Step(key(1), Action.RESOLVE, yes, null);
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(delegate, resolve), true) == Recovery.RESOLVED_MODEL, "delegate then resolve");
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(delegate, delegate), true) == Recovery.REJECTED, "cursor replay");
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(resolve), true) == Recovery.REJECTED, "skip handler");
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(delegate), true) == Recovery.REJECTED, "fallthrough");
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(delegate, new Step(key(1), Action.RESOLVE, unknown, null)), true) == Recovery.UNKNOWN, "unknown postcondition");
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(delegate, new Step(key(1), Action.RESOLVE, no, null)), true) == Recovery.REJECTED, "false postcondition");
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(new Step(key(2), Action.FAIL, null, outcome(2, 11))), true) == Recovery.REROUTE_REQUIRED, "handler failure");
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(new Step(key(2), Action.FAIL, null, thrown)), true) == Recovery.REJECTED, "failure identity replay");
        require(verifyRecovery(f, thrown, plan, trace, chain, List.of(delegate, new Step(key(1), Action.DELEGATE, null, null)), true) == Recovery.DELEGATED_OUT, "exhausted recovery");
        require(verifyRecovery(f, thrown, plan, List.of(new Event(key(2), outcome(4, 11)), trace.getLast()), chain, List.of(), true) == Recovery.REROUTE_REQUIRED, "cancellation wins");
        require(verifyRecovery(f, thrown, plan, trace, List.of(new VerifyExceptionRoutes.Handler(key(3), VerifyExceptionRoutes.Kind.TRAP, yes, yes), recover(2)), List.of(delegate), true) == Recovery.REJECTED, "ordinary handler priority");
        require(verifyRecovery(f, thrown, plan, trace.subList(0, 1), chain, List.of(delegate, resolve), true) == Recovery.REJECTED, "recovery cannot bypass missing cleanup");
        require(verifyRecovery(f, thrown, plan, List.of(new Event(key(2), outcome(1, 11)), trace.getLast()), chain,
                List.of(new Step(key(2), Action.FAIL, null, outcome(2, 11))), true) == Recovery.REJECTED, "cleanup occurrence replay");
        System.out.println("PASS " + cases + " cleanup configurations and 21 targeted controls (reference only)");
    }
}
