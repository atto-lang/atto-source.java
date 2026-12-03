import dev.oreslang.runtime.GuestErrorValue;
import dev.oreslang.runtime.GuestOrdinaryThrow;

/** Exercises the production guest-error carrier directly, not a reference copy. */
public final class VerifyTypedGuestErrorCarrier {
    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void rejects(Class<? extends RuntimeException> kind, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            require(kind.isInstance(failure), "wrong rejection kind");
            return;
        }
        throw new AssertionError("missing rejection");
    }

    private static GuestErrorValue create(int kind, Object original) {
        return switch (kind) {
            case 0 -> GuestErrorValue.baseError("guest-owned message");
            case 1 -> GuestErrorValue.arithmeticOverflow();
            case 2 -> GuestErrorValue.divisionByZero();
            case 3 -> GuestErrorValue.optionUnwrap();
            case 4 -> GuestErrorValue.resultUnwrap(original);
            default -> throw new AssertionError("unknown fixture kind");
        };
    }

    public static void main(String[] args) {
        String[] names = {"Error", "ArithmeticOverflowError", "DivisionByZeroError",
                "OptionUnwrapError", "ResultUnwrapError"};
        String[] diagnostics = {"ordinary guest throw", "ORES_I64_OVERFLOW",
                "ORES_I64_DIVISION_BY_ZERO", "ORES_OPTION_UNWRAP", "ORES_RESULT_UNWRAP"};
        int[] codes = {0, 0x10001, 0x10002, 0x10003, 0x10004};
        long transfers = 0;
        for (int kind = 0; kind < names.length; kind++) {
            for (int sample = 0; sample < 256; sample++) {
                Object original = new Object();
                GuestErrorValue error = create(kind, original);
                require(error != create(kind, original), "nominal identity");
                require(!Throwable.class.isInstance(error), "payload is not control");
                require(error.nominalType().equals(names[kind]), "nominal tag");
                require(error.abiCode() == codes[kind], "local code");
                require(error.diagnostic().equals(diagnostics[kind]), "diagnostic");
                require(error.toString().equals(names[kind]), "implicit display");
                require(error.payload() == (kind == 4 ? original : null), "original payload");
                GuestOrdinaryThrow previous = null;
                for (int step = 0; step < 64; step++) {
                    try {
                        throw GuestOrdinaryThrow.signal(error);
                    } catch (GuestOrdinaryThrow current) {
                        require(current != previous, "fresh dynamic signal");
                        require(current.error() == error, "preserved Error identity");
                        require(current.error().payload() == (kind == 4 ? original : null), "preserved nested payload");
                        require(current.getCause() == null, "no host cause");
                        require(current.getStackTrace().length == 0, "stackless carrier");
                        require(current.getMessage().equals(diagnostics[kind]), "stable diagnostic");
                        previous = current;
                        transfers++;
                    }
                }
            }
        }
        for (int length = 0; length <= 4096; length++) {
            String message = "x".repeat(length);
            GuestErrorValue error = GuestErrorValue.baseError(message);
            require(error.message().equals(message), "message preservation");
            require(GuestOrdinaryThrow.signal(error).getMessage().equals(diagnostics[0]), "message-independent diagnostic");
        }
        rejects(NullPointerException.class, () -> GuestErrorValue.baseError(null));
        rejects(IllegalArgumentException.class, () -> GuestErrorValue.baseError("x".repeat(4097)));
        rejects(IllegalArgumentException.class, () -> GuestErrorValue.baseError("x".repeat(8192)));
        rejects(NullPointerException.class, () -> GuestOrdinaryThrow.signal(null));
        require(transfers == 81920, "transfer inventory");
        System.out.println("TYPED_GUEST_ERROR_CARRIER_PASS transfers=81920 kinds=5 message_lengths=4097 rejects=4");
    }
}
