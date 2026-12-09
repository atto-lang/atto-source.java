package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TrapOptionAbsenceCarrierTest {
    @Test void absenceIsNominallyDistinctAndNotAThrow() {
        GuestErrorValue a = GuestErrorValue.optionAbsent();
        GuestErrorValue b = GuestErrorValue.optionAbsent();
        assertEquals("OptionAbsentError", a.nominalType());
        assertEquals("OptionAbsentError", a.toString());
        assertEquals("ATTO_OPTION_ABSENT", a.diagnostic());
        assertNull(a.payload());
        assertNotSame(a, b);
        assertNotEquals(a.nominalType(), GuestErrorValue.optionUnwrap().nominalType());
        assertNotEquals(a.nominalType(), GuestErrorValue.baseError(a.message()).nominalType());
        assertThrows(IllegalStateException.class, a::abiCode);
    }

    @Test void existingErrorCodesAndOriginalPayloadRemainUnchanged() {
        Object payload = new Object();
        assertEquals(0, GuestErrorValue.baseError("test").abiCode());
        assertEquals(0x0001_0001, GuestErrorValue.arithmeticOverflow().abiCode());
        assertEquals(0x0001_0002, GuestErrorValue.divisionByZero().abiCode());
        assertEquals(0x0001_0003, GuestErrorValue.optionUnwrap().abiCode());
        GuestErrorValue failed = GuestErrorValue.resultUnwrap(payload);
        assertEquals(0x0001_0004, failed.abiCode());
        assertSame(payload, failed.payload());
    }
}
