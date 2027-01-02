package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.util.List;

import static dev.oreslang.runtime.HttpRequestAdmission.Decision.*;
import static org.junit.jupiter.api.Assertions.*;

class HttpRequestAdmissionTest {
    @Test void controlDispatchDoesNotHaveToWinTheQueueRaceTwice() {
        var window = new HttpRequestAdmission.Window(0L, 2_000);
        assertEquals(500, window.waitMillis());
        assertTrue(window.canDispatch(80_000_000L, 705_000_000L));
        assertTrue(window.canDispatch(499_999_999L, 1_999_999_999L));
        assertFalse(window.canDispatch(500_000_000L, 500_000_000L));
        assertFalse(window.canDispatch(1L, 2_000_000_000L));
    }

    @Test void waitStaysBoundedForShortAndLongDeadlinesAcrossClockWrap() {
        long start = Long.MAX_VALUE - 500_000L;
        var window = new HttpRequestAdmission.Window(start, 8);
        assertEquals(2, window.waitMillis());
        assertTrue(window.canDispatch(start + 1_000_000L, start + 7_999_999L));
        assertFalse(window.canDispatch(start + 2_000_000L, start + 3_000_000L));
        assertFalse(window.canDispatch(start, start + 8_000_000L));
        assertEquals(1_000, new HttpRequestAdmission.Window(0L, Integer.MAX_VALUE).waitMillis());
    }

    @Test void aFlushAllowsWaitingButDoesNotFreeAPermit() {
        var gate = new HttpRequestAdmission<String>(1);
        assertEquals(ADMIT, gate.request(null));
        assertEquals(REJECT, gate.request("before-flush"));
        gate.flushedOwner();
        assertEquals(WAIT, gate.request(null));
        assertEquals(WAIT, gate.request("first"));
        assertEquals(REJECT, gate.request("second"));
        assertThrows(IllegalStateException.class, () -> gate.release(false));
        assertEquals("first", gate.release(true));
        assertFalse(gate.expire("first"));
        assertEquals(REJECT, gate.request(null));
        assertNull(gate.release(false));
        assertEquals(ADMIT, gate.request(null));
    }

    @Test void retirementDuringTimerSetupCannotLoseACredit() {
        var gate = new HttpRequestAdmission<String>(1);
        assertEquals(ADMIT, gate.request(null));
        gate.flushedOwner();
        assertEquals(WAIT, gate.request(null));
        assertNull(gate.release(true));
        assertEquals(ADMIT, gate.request("ready"));
        assertFalse(gate.expire("ready"));
        assertNull(gate.release(false));
        assertThrows(IllegalStateException.class, () -> gate.release(false));
    }

    @Test void expiryAndShutdownEachRemoveOnlyTheirOwnWaiters() {
        var gate = new HttpRequestAdmission<Integer>(3);
        for (int i = 0; i < 3; i++) {
            assertEquals(ADMIT, gate.request(null));
            gate.flushedOwner();
        }
        for (int i = 0; i < 3; i++) assertEquals(WAIT, gate.request(i));
        assertTrue(gate.expire(0));
        assertFalse(gate.expire(0));
        assertEquals(1, gate.release(true));
        assertEquals(List.of(2), gate.close());
        assertTrue(gate.close().isEmpty());
        assertFalse(gate.expire(2));
        assertNull(gate.release(false));
        assertNull(gate.release(true));
        assertNull(gate.release(true));
        assertEquals(REJECT, gate.request(null));
    }

    @Test void waitingIsBoundedEvenOnALargeListener() {
        var gate = new HttpRequestAdmission<Integer>(96);
        for (int i = 0; i < 96; i++) {
            assertEquals(ADMIT, gate.request(null));
            gate.flushedOwner();
        }
        for (int i = 0; i < 64; i++) assertEquals(WAIT, gate.request(i));
        assertEquals(REJECT, gate.request(64));
        for (int i = 0; i < 64; i++) assertEquals(i, gate.release(true));
        for (int i = 0; i < 32; i++) assertNull(gate.release(true));
        for (int i = 0; i < 64; i++) assertNull(gate.release(false));
        assertThrows(IllegalStateException.class, gate::flushedOwner);
    }
}
