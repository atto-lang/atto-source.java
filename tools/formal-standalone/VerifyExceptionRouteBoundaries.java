import java.util.ArrayList;
import java.util.List;

/** Boundary and metamorphic checks of the reference, not compiler refinement. */
public final class VerifyExceptionRouteBoundaries {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static VerifyExceptionRoutes.Handler handler(int i, VerifyExceptionRoutes.Kind kind,
            VerifyExceptionRoutes.Evidence active, VerifyExceptionRoutes.Evidence matches) {
        return new VerifyExceptionRoutes.Handler(new VerifyExceptionRoutes.Key(i + 1L, 1), kind, active, matches);
    }
    public static void main(String[] args) {
        var yes = VerifyExceptionRoutes.Evidence.YES;
        var no = VerifyExceptionRoutes.Evidence.NO;
        var unknown = VerifyExceptionRoutes.Evidence.UNKNOWN;
        var catchKind = VerifyExceptionRoutes.Kind.CATCH;
        var recover = VerifyExceptionRoutes.Kind.RECOVER;
        long cases = 0;
        // Sweep every valid length, every single candidate position and both
        // ordinary/recovery priority classes; the independent rank oracle must agree.
        for (int n = 0; n <= 64; n++) {
            for (int pos = -1; pos < n; pos++) {
                for (var kind : VerifyExceptionRoutes.Kind.values()) {
                    for (var active : VerifyExceptionRoutes.Evidence.values()) {
                        var stack = new ArrayList<VerifyExceptionRoutes.Handler>();
                        for (int i = 0; i < n; i++) {
                            stack.add(handler(i, i == pos ? kind : catchKind, i == pos ? active : no, yes));
                        }
                        for (var channel : VerifyExceptionRoutes.Channel.values()) {
                            var f = new VerifyExceptionRoutes.Failure(new VerifyExceptionRoutes.Key(100, 2), channel);
                            for (var boundary : VerifyExceptionRoutes.Boundary.values()) {
                                var actual = VerifyExceptionRoutes.next(f, stack, boundary, true);
                                check(actual.equals(VerifyExceptionRoutes.oracle(f, stack, boundary, true)), "rank mismatch");
                                check(actual.failure() == f, "lost original failure");
                                cases++;
                            }
                        }
                    }
                }
            }
        }
        // Exercise every distinct pair of positions at the maximum accepted depth.
        for (int i = 0; i < 64; i++) for (int j = i + 1; j < 64; j++) {
            for (var a : VerifyExceptionRoutes.Kind.values()) for (var b : VerifyExceptionRoutes.Kind.values()) {
                for (var ea : VerifyExceptionRoutes.Evidence.values()) for (var eb : VerifyExceptionRoutes.Evidence.values()) {
                    var stack = new ArrayList<VerifyExceptionRoutes.Handler>();
                    for (int k = 0; k < 64; k++) {
                        stack.add(handler(k, k == i ? a : k == j ? b : catchKind,
                                k == i ? ea : k == j ? eb : no, yes));
                    }
                    var f = new VerifyExceptionRoutes.Failure(new VerifyExceptionRoutes.Key(100, 2),
                            VerifyExceptionRoutes.Channel.THROW);
                    var actual = VerifyExceptionRoutes.next(f, stack, VerifyExceptionRoutes.Boundary.ACTOR, true);
                    check(actual.equals(VerifyExceptionRoutes.oracle(f, stack, VerifyExceptionRoutes.Boundary.ACTOR, true)),
                            "two-candidate rank mismatch");
                    cases++;
                }
            }
        }
        var f = new VerifyExceptionRoutes.Failure(new VerifyExceptionRoutes.Key(100, 2), VerifyExceptionRoutes.Channel.THROW);
        var stack = new ArrayList<VerifyExceptionRoutes.Handler>();
        for (int i = 0; i < 65; i++) stack.add(handler(i, catchKind, no, yes));
        var boundary = VerifyExceptionRoutes.Boundary.ACTOR;
        var denied = VerifyExceptionRoutes.Destination.UNKNOWN;
        check(VerifyExceptionRoutes.next(f, stack, boundary, true).destination() == denied,
                "65 distinct entries must fail closed");
        stack.remove(64);
        check(VerifyExceptionRoutes.next(f, stack, boundary, true).destination() ==
                VerifyExceptionRoutes.Destination.SUPERVISOR, "64 distinct inactive entries must pass");
        stack.set(63, stack.get(0));
        check(VerifyExceptionRoutes.next(f, stack, boundary, true).destination() == denied,
                "nonadjacent duplicate identity");
        var uncertain = handler(0, catchKind, yes, unknown);
        var later = handler(1, recover, yes, yes);
        check(VerifyExceptionRoutes.next(f, List.of(uncertain, later), boundary, true).destination() == denied,
                "uncertain ordinary catch outranks recovery");
        check(VerifyExceptionRoutes.next(f, List.of(later), boundary, false).destination() == denied,
                "incomplete snapshot fails closed");
        check(cases == 568701L, "unexpected inventory size " + cases);
        System.out.println("EXCEPTION_ROUTE_BOUNDARY_PASS cases=" + cases + " controls=5");
    }
}
