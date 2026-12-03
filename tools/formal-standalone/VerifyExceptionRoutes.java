import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Reference model only: next exceptional destination in one dynamic task/actor
 * domain. Input is a hypothetical compiler-resolved, inner-first snapshot.
 * Not a compiler producer, cleanup executor, recovery or liveness proof.
 */
public final class VerifyExceptionRoutes {
    enum Channel { THROW, RAISE, PANIC, ERR, NONE, CANCEL, HOST_FATAL }
    enum Kind { CATCH, TRAP, RECOVER }
    enum Evidence { YES, NO, UNKNOWN }
    enum Boundary { ACTOR, TASK, ROOT }
    enum Destination {
        CATCH, TRAP_ERR_PENDING, RECOVER_CANDIDATE, SUPERVISOR,
        TASK_FAILURE, ROOT_FAILURE, RESULT_PENDING, SCHEDULER, HOST, UNKNOWN
    }
    record Key(long invocation, int site) {
        Key {
            if (invocation <= 0 || site <= 0) throw new IllegalArgumentException("invalid site identity");
        }
    }
    record Handler(Key key, Kind kind, Evidence active, Evidence matches) {
        Handler {
            Objects.requireNonNull(key);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(active);
            Objects.requireNonNull(matches);
            if (kind != Kind.CATCH && matches != Evidence.YES)
                throw new IllegalArgumentException("non-catch match must be YES");
        }
    }
    record Failure(Key origin, Channel channel) {
        Failure { Objects.requireNonNull(origin); Objects.requireNonNull(channel); }
    }
    record Route(Failure failure, Destination destination, Key handler) {}

    static Route next(Failure f, List<Handler> stack, Boundary boundary, boolean complete) {
        Objects.requireNonNull(f);
        Objects.requireNonNull(stack);
        Objects.requireNonNull(boundary);
        if (!complete || stack.size() > 64)
            return new Route(f, Destination.UNKNOWN, null);
        List<Handler> snapshot = List.copyOf(stack);
        Set<Key> unique = new HashSet<>();
        for (Handler h : snapshot)
            if (!unique.add(h.key())) return new Route(f, Destination.UNKNOWN, null);

        if (f.channel() == Channel.THROW) {
            Route ordinary = search(f, snapshot, false);
            if (ordinary != null) return ordinary;
        }
        if (f.channel() == Channel.THROW || f.channel() == Channel.RAISE) {
            Route recover = search(f, snapshot, true);
            if (recover != null) return recover;
        }
        Destination end = switch (f.channel()) {
            case ERR, NONE -> Destination.RESULT_PENDING;
            case CANCEL -> Destination.SCHEDULER;
            case HOST_FATAL -> Destination.HOST;
            case THROW, RAISE, PANIC -> switch (boundary) {
                case ACTOR -> Destination.SUPERVISOR;
                case TASK -> Destination.TASK_FAILURE;
                case ROOT -> Destination.ROOT_FAILURE;
            };
        };
        return new Route(f, end, null);
    }

    private static Route search(Failure f, List<Handler> stack, boolean recovering) {
        for (Handler h : stack) {
            if ((h.kind() == Kind.RECOVER) != recovering) continue;
            if (h.active() == Evidence.NO || h.matches() == Evidence.NO) continue;
            if (h.active() == Evidence.UNKNOWN || h.matches() == Evidence.UNKNOWN)
                return new Route(f, Destination.UNKNOWN, null);
            Destination d = switch (h.kind()) {
                case CATCH -> Destination.CATCH;
                case TRAP -> Destination.TRAP_ERR_PENDING;
                case RECOVER -> Destination.RECOVER_CANDIDATE;
            };
            return new Route(f, d, h.key());
        }
        return null;
    }

    // Independent oracle: rank eligible handlers lexicographically by
    // ordinary-before-recover priority and then by dynamic stack position.
    static Route oracle(Failure f, List<Handler> stack, Boundary boundary, boolean complete) {
        if (!complete) return new Route(f, Destination.UNKNOWN, null);
        int best = Integer.MAX_VALUE;
        Handler winner = null;
        for (int i = 0; i < stack.size(); i++) {
            Handler h = stack.get(i);
            int priority = switch (f.channel()) {
                case THROW -> h.kind() == Kind.RECOVER ? 1 : 0;
                case RAISE -> h.kind() == Kind.RECOVER ? 0 : -1;
                default -> -1;
            };
            if (priority < 0 || h.active() == Evidence.NO || h.matches() == Evidence.NO) continue;
            int rank = priority * 64 + i;
            if (rank < best) { best = rank; winner = h; }
        }
        if (winner != null) {
            if (winner.active() != Evidence.YES || winner.matches() != Evidence.YES)
                return new Route(f, Destination.UNKNOWN, null);
            return new Route(f, switch (winner.kind()) {
                case CATCH -> Destination.CATCH;
                case TRAP -> Destination.TRAP_ERR_PENDING;
                case RECOVER -> Destination.RECOVER_CANDIDATE;
            }, winner.key());
        }
        if (f.channel() == Channel.ERR || f.channel() == Channel.NONE)
            return new Route(f, Destination.RESULT_PENDING, null);
        if (f.channel() == Channel.CANCEL) return new Route(f, Destination.SCHEDULER, null);
        if (f.channel() == Channel.HOST_FATAL) return new Route(f, Destination.HOST, null);
        return new Route(f, switch (boundary) {
            case ACTOR -> Destination.SUPERVISOR;
            case TASK -> Destination.TASK_FAILURE;
            case ROOT -> Destination.ROOT_FAILURE;
        }, null);
    }

    static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
    static List<Handler> variants(long invocation) {
        var result = new java.util.ArrayList<Handler>();
        for (Kind kind : Kind.values())
            for (Evidence active : Evidence.values())
                for (Evidence matches : Evidence.values())
                    if (kind == Kind.CATCH || matches == Evidence.YES)
                        result.add(new Handler(new Key(invocation, 1), kind, active, matches));
        return result;
    }
    public static void main(String[] args) {
        require(args.length == 0, "no arguments");
        long checked = 0;
        for (Handler a : variants(1))
            for (Handler b : variants(2))
                for (Handler c : variants(3))
                    for (Channel channel : Channel.values())
                        for (Boundary boundary : Boundary.values())
                            for (boolean complete : new boolean[]{true, false}) {
                                Failure f = new Failure(new Key(1, 2), channel);
                                List<Handler> stack = List.of(a, b, c);
                                Route actual = next(f, stack, boundary, complete);
                                require(actual.equals(oracle(f, stack, boundary, complete)),
                                        "route mismatch " + stack + " " + channel + " " + boundary);
                                require(actual.failure() == f, "failure identity lost");
                                checked++;
                            }
        Failure f = new Failure(new Key(1, 2), Channel.THROW);
        Handler inner = new Handler(new Key(1, 1), Kind.RECOVER, Evidence.YES, Evidence.YES);
        Handler outer = new Handler(new Key(2, 1), Kind.TRAP, Evidence.YES, Evidence.YES);
        require(next(f, List.of(inner, outer), Boundary.ACTOR, true).handler().equals(outer.key()),
                "outer trap must outrank inner recovery, even at same lexical site");
        require(next(f, List.of(inner), Boundary.TASK, true).destination() == Destination.RECOVER_CANDIDATE,
                "only current task's registrations are eligible");
        require(next(f, List.of(), Boundary.TASK, true).destination() == Destination.TASK_FAILURE,
                "no implicit caller handler across independent task");
        require(next(f, List.of(inner, inner), Boundary.ACTOR, true).destination() == Destination.UNKNOWN,
                "duplicate dynamic identity");
        require(next(f, java.util.Collections.nCopies(65, inner), Boundary.ACTOR, true)
                .destination() == Destination.UNKNOWN, "budget exceeded");
        System.out.println("PASS " + checked + " bounded route selections plus five controls (reference only)");
    }
}
