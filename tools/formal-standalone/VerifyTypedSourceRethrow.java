import dev.oreslang.runtime.GuestErrorValue;
import dev.oreslang.runtime.GuestOrdinaryThrow;

/** Production carrier provenance and identity checks. */
public final class VerifyTypedSourceRethrow {
    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    public static void main(String[] args) {
        long transfers = 0;
        for (int sample = 0; sample < 256; sample++) {
            Object payload = new Object();
            GuestErrorValue[] errors = {GuestErrorValue.baseError("source"),
                GuestErrorValue.arithmeticOverflow(), GuestErrorValue.divisionByZero(),
                GuestErrorValue.optionUnwrap(), GuestErrorValue.resultUnwrap(payload)};
            for (GuestErrorValue error : errors) {
                GuestOrdinaryThrow builtin = GuestOrdinaryThrow.signal(error);
                require(!builtin.isExplicitSourceThrow(), "builtin provenance");
                GuestOrdinaryThrow previous = builtin;
                for (int step = 0; step < 64; step++) {
                    try {
                        throw GuestOrdinaryThrow.sourceRethrow(previous.error());
                    } catch (GuestOrdinaryThrow current) {
                        require(current != previous, "fresh transfer");
                        require(current.error() == error, "same error");
                        require(current.isExplicitSourceThrow(), "source provenance");
                        require(current.getCause() == null, "no cause");
                        require(current.getStackTrace().length == 0, "stackless");
                        require(current.getMessage().equals(builtin.getMessage()), "stable diagnostic");
                        require(current.error().payload() == error.payload(), "same payload");
                        previous = current;
                        transfers++;
                    }
                }
                require(!GuestOrdinaryThrow.signal(previous.error()).isExplicitSourceThrow(), "no provenance leak");
            }
        }
        try {
            GuestOrdinaryThrow.sourceRethrow(null);
            throw new AssertionError("null admitted");
        } catch (NullPointerException expected) {
            // Null cannot create a source signal.
        }
        require(transfers == 81920, "inventory");
        System.out.println("TYPED_SOURCE_RETHROW_PASS transfers=81920 kinds=5 null_rejected=1");
    }
}
