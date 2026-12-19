package dev.oreslang.runtime;

/** Standalone exact-source host oracle; not compiler or guest execution. */
public final class TrapNoneErrorOracle {
    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }

    public static void main(String[] args) {
        var a = GuestErrorValue.noneError();
        var b = GuestErrorValue.noneError();
        var unwrap = GuestErrorValue.optionUnwrap();
        var original = new Object();
        var result = GuestErrorValue.resultUnwrap(original);
        check(a != b, "fresh guest identity");
        check(a.nominalType().equals("NoneError"), "nominal type");
        check(a.abiCode() == 0x0002_0001, "candidate ABI");
        check(a.payload() == null, "payload free");
        check(a.diagnostic().equals("ATTO_TRAP_NONE"), "distinct diagnostic");
        check(a.toString().equals("NoneError"), "safe display");
        check(!a.nominalType().equals(unwrap.nominalType()), "not OptionUnwrapError");
        check(a.abiCode() != unwrap.abiCode(), "unwrap code distinct");
        check(a.abiCode() != result.abiCode(), "result unwrap code distinct");
        check(result.payload() == original, "original unwrap payload");
        check(a.abiCode() != GuestErrorValue.arithmeticOverflow().abiCode(), "overflow distinct");
        check(a.abiCode() != GuestErrorValue.divisionByZero().abiCode(), "zero division distinct");
        check(a.abiCode() != GuestErrorValue.baseError("optional success is absent").abiCode(), "base error distinct");
        System.out.println("PASS: 13 host assertions; zero guest executions");
    }
}
