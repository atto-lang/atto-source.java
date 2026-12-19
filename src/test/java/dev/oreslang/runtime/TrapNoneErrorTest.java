package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TrapNoneErrorTest {
    @Test void absenceIsNominalFreshPayloadFreeData() {
        var a = GuestErrorValue.noneError();
        var b = GuestErrorValue.noneError();
        assertNotSame(a, b);
        assertEquals("NoneError", a.nominalType());
        assertEquals(131073, a.abiCode());
        assertNull(a.payload());
        assertEquals("ATTO_TRAP_NONE", a.diagnostic());
        assertEquals("NoneError", a.toString());
    }

    @Test void unwrapAndExistingErrorIdentitiesDoNotCollide() {
        var a = GuestErrorValue.noneError();
        var unwrap = GuestErrorValue.optionUnwrap();
        var original = new Object();
        var result = GuestErrorValue.resultUnwrap(original);
        assertNotEquals(a.nominalType(), unwrap.nominalType());
        assertNotEquals(a.abiCode(), unwrap.abiCode());
        assertNotEquals(a.abiCode(), result.abiCode());
        assertSame(original, result.payload());
        assertNotEquals(a.abiCode(), GuestErrorValue.arithmeticOverflow().abiCode());
        assertNotEquals(a.abiCode(), GuestErrorValue.divisionByZero().abiCode());
        assertNotEquals(a.abiCode(), GuestErrorValue.baseError(a.message()).abiCode());
    }
}
