package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

final class NativeHttpOctetBridgeTest {
    @Test void exactInboundAndOutboundOctetRepresentationsCompose() {
        List<Integer> outbound = new ArrayList<>();
        List<Long> inbound = new ArrayList<>();
        List<Object> mixed = new ArrayList<>();
        byte[] expected = new byte[256];
        for (int n = 0; n < 256; n++) {
            outbound.add(n);
            inbound.add((long)n);
            if ((n & 1) == 0) mixed.add(Integer.valueOf(n));
            else mixed.add(Long.valueOf(n));
            expected[n] = (byte)n;
        }
        assertArrayEquals(expected, NativeHttp.byteBuffer(outbound, 256));
        assertArrayEquals(expected, NativeHttp.byteBuffer(inbound, 256));
        assertArrayEquals(expected, NativeHttp.byteBuffer(mixed, 256));
        assertArrayEquals(new byte[0], NativeHttp.byteBuffer(List.of(), 0));
    }

    @Test void rejectsNonOctetsWithoutNarrowingOrCoercion() {
        for (Object invalid : Arrays.asList(-1, 256, -1L, 256L, Long.MAX_VALUE,
                Integer.MAX_VALUE, 1.0, Double.NaN, Float.valueOf(1),
                BigInteger.ONE, "1", true, null)) {
            assertThrows(IllegalArgumentException.class,
                    () -> NativeHttp.byteBuffer(Arrays.asList(0, invalid, 255), 3));
        }
        assertThrows(IllegalArgumentException.class,
                () -> NativeHttp.byteBuffer(List.of(0, 1), 1));
    }
}
