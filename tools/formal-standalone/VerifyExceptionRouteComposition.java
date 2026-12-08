import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/** Compositional reference plus differential checks of the standalone route model. */
public final class VerifyExceptionRouteComposition {
    private record Summary(VerifyExceptionRoutes.Handler ordinary, VerifyExceptionRoutes.Handler recover) {
        Summary then(Summary right) {
            return new Summary(ordinary != null ? ordinary : right.ordinary,
                    recover != null ? recover : right.recover);
        }
    }
    private static final Summary EMPTY = new Summary(null, null);

    private static Summary singleton(VerifyExceptionRoutes.Handler h) {
        if (h.active() == VerifyExceptionRoutes.Evidence.NO || h.matches() == VerifyExceptionRoutes.Evidence.NO)
            return EMPTY;
        return h.kind() == VerifyExceptionRoutes.Kind.RECOVER ? new Summary(null, h) : new Summary(h, null);
    }
    private static Summary summarize(List<VerifyExceptionRoutes.Handler> stack) {
        Summary result = EMPTY;
        for (var h : stack) result = result.then(singleton(h));
        return result;
    }
    private static VerifyExceptionRoutes.Route resolve(Summary s, VerifyExceptionRoutes.Failure f,
            VerifyExceptionRoutes.Boundary boundary) {
        var h = switch (f.channel()) {
            case THROW -> s.ordinary() != null ? s.ordinary() : s.recover();
            case RAISE -> s.recover();
            default -> null;
        };
        if (h != null) {
            if (h.active() != VerifyExceptionRoutes.Evidence.YES || h.matches() != VerifyExceptionRoutes.Evidence.YES)
                return new VerifyExceptionRoutes.Route(f, VerifyExceptionRoutes.Destination.UNKNOWN, null);
            var d = switch (h.kind()) {
                case CATCH -> VerifyExceptionRoutes.Destination.CATCH;
                case TRAP -> VerifyExceptionRoutes.Destination.TRAP_ERR_PENDING;
                case RECOVER -> VerifyExceptionRoutes.Destination.RECOVER_CANDIDATE;
            };
            return new VerifyExceptionRoutes.Route(f, d, h.key());
        }
        var d = switch (f.channel()) {
            case ERR, NONE -> VerifyExceptionRoutes.Destination.RESULT_PENDING;
            case CANCEL -> VerifyExceptionRoutes.Destination.SCHEDULER;
            case HOST_FATAL -> VerifyExceptionRoutes.Destination.HOST;
            case THROW, RAISE, PANIC -> switch (boundary) {
                case ACTOR -> VerifyExceptionRoutes.Destination.SUPERVISOR;
                case TASK -> VerifyExceptionRoutes.Destination.TASK_FAILURE;
                case ROOT -> VerifyExceptionRoutes.Destination.ROOT_FAILURE;
            };
        };
        return new VerifyExceptionRoutes.Route(f, d, null);
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        // Each component is first eligible or absent. Left-biased choice is associative:
        // both bracketings choose the first non-null value. Its product has EMPTY as identity.
        // Induction on concatenation yields the same summary for any finite ordered stack.
        // Admission (complete, unique keys, depth <=64) is a separate precondition.
        var ordinary = new ArrayList<VerifyExceptionRoutes.Handler>();
        var recover = new ArrayList<VerifyExceptionRoutes.Handler>();
        ordinary.add(null); recover.add(null);
        for (var h : VerifyExceptionRoutes.variants(1)) {
            var s = singleton(h);
            if (s.ordinary() != null) ordinary.add(s.ordinary());
            if (s.recover() != null) recover.add(s.recover());
        }
        var summaries = new ArrayList<Summary>();
        for (var a : ordinary) for (var b : recover) summaries.add(new Summary(a, b));
        long algebra = 0;
        for (var a : summaries) {
            require(a.then(EMPTY).equals(a) && EMPTY.then(a).equals(a), "identity");
            for (var b : summaries) for (var c : summaries) {
                require(a.then(b).then(c).equals(a.then(b.then(c))), "associativity");
                algebra++;
            }
        }
        var random = new SplittableRandom(0x4154544fL);
        var variants = new ArrayList<List<VerifyExceptionRoutes.Handler>>();
        for (int i = 0; i < 64; i++) variants.add(VerifyExceptionRoutes.variants(i + 1L));
        long routes = 0, partitions = 0, incomplete = 0;
        for (int n = 0; n <= 64; n++) for (int sample = 0; sample < 256; sample++) {
            var stack = new ArrayList<VerifyExceptionRoutes.Handler>();
            for (int i = 0; i < n; i++) stack.add(variants.get(i).get(random.nextInt(variants.get(i).size())));
            var summary = summarize(stack);
            for (int split = 0; split <= n; split++) {
                require(summary.equals(summarize(stack.subList(0, split)).then(summarize(stack.subList(split, n)))), "partition");
                partitions++;
            }
            for (var channel : VerifyExceptionRoutes.Channel.values()) for (var boundary : VerifyExceptionRoutes.Boundary.values()) {
                var f = new VerifyExceptionRoutes.Failure(new VerifyExceptionRoutes.Key(100, 2), channel);
                var actual = VerifyExceptionRoutes.next(f, stack, boundary, true);
                require(actual.equals(resolve(summary, f, boundary)) && actual.failure() == f, "route differential");
                routes++;
                var denied = VerifyExceptionRoutes.next(f, stack, boundary, false);
                require(denied.destination() == VerifyExceptionRoutes.Destination.UNKNOWN && denied.handler() == null
                        && denied.failure() == f, "incomplete admission");
                incomplete++;
            }
        }
        require(summaries.size() == 21 && algebra == 9261, "algebra inventory");
        require(routes == 349440 && incomplete == routes && partitions == 549120, "differential inventory");
        System.out.printf("EXCEPTION_ROUTE_COMPOSITION_PASS summaries=%d algebra=%d routes=%d partitions=%d incomplete=%d%n",
                summaries.size(), algebra, routes, partitions, incomplete);
    }
}
