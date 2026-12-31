import dev.oreslang.runtime.AsyncTrapAdmission;
import dev.oreslang.runtime.GuestErrorValue;
import dev.oreslang.runtime.GuestOrdinaryThrow;
import dev.oreslang.runtime.SourceBoundaryTrace;

/** Actual production-carrier/async-admission correspondence, no guest evaluator. */
public final class VerifyTypedAsyncBoundary {
    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static GuestOrdinaryThrow signal(GuestErrorValue error, boolean explicit) {
        return explicit ? GuestOrdinaryThrow.sourceRethrow(error) : GuestOrdinaryThrow.signal(error);
    }

    public static void main(String[] args) {
        Object payload = new Object();
        GuestErrorValue[] errors = {GuestErrorValue.baseError("message"),
                GuestErrorValue.arithmeticOverflow(), GuestErrorValue.divisionByZero(),
                GuestErrorValue.optionUnwrap(), GuestErrorValue.resultUnwrap(payload)};
        long checks = 0, accepted = 0, rejected = 0, boundaryChecks = 0;
        for (GuestErrorValue error : errors) for (boolean explicit : new boolean[]{false, true}) {
            GuestOrdinaryThrow failure = signal(error, explicit);
            for (int depth = 0; depth <= 64; depth++) {
                require(failure.getSuppressed().length == depth, "trace depth");
                for (boolean cancelling : new boolean[]{false, true}) {
                    for (boolean retired : new boolean[]{false, true}) {
                        boolean expected = !cancelling && retired;
                        require(AsyncTrapAdmission.accepts(failure, cancelling, retired) == expected, "admission");
                        require(failure.error() == error && failure.isExplicitSourceThrow() == explicit, "identity and provenance");
                        checks++;
                        if (expected) accepted++; else rejected++;
                    }
                }
                SourceBoundaryTrace.record(failure, "fixture.atto", "work", "await");
            }
            require(failure.getSuppressed().length == 64, "trace cap");
            require(AsyncTrapAdmission.accepts(failure, false, true), "capped trace");
            require(!AsyncTrapAdmission.accepts(new java.util.concurrent.CompletionException(failure), false, true), "wrapped signal");
            failure.addSuppressed(failure.getSuppressed()[0]);
            require(!AsyncTrapAdmission.accepts(failure, false, true), "over-limit trace");
            boundaryChecks += 3;
        }
        require(checks == 2600 && accepted == 650 && rejected == 1950 && boundaryChecks == 30, "inventory");
        System.out.println("TYPED_ASYNC_BOUNDARY_PASS checks=2600 accepted=650 rejected=1950 boundaries=30");
    }
}
