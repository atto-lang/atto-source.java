package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorCallScalarProfileTest {
    @Test
    void admitsOnlyCanonicalLongAndBooleanCells() {
        for (Object value : List.of(Long.MIN_VALUE, Long.MAX_VALUE, 0L, -1L, 42L, true, false)) {
            assertEquals(value, GuestScalarFrameCodec.decodeCallScalar(
                    GuestScalarFrameCodec.encode(List.of(value))));
        }
    }

    @Test
    void rejectsOtherPrimitiveTypesWithoutChangingGeneralCodec() {
        for (Object value : List.of((byte) 1, (short) 2, 3, 4.0f, 5.0d, 'x')) {
            byte[] slot = GuestScalarFrameCodec.encode(List.of(value));
            assertEquals(value, GuestScalarFrameCodec.decode(slot).getFirst());
            assertThrows(IllegalArgumentException.class,
                    () -> GuestScalarFrameCodec.decodeCallScalar(slot));
        }
    }

    @Test
    void rejectsMalformedOrMultiCellInput() {
        for (byte[] slot : new byte[][] { null, new byte[0], new byte[8], new byte[10],
                new byte[9], ByteBuffer.allocate(9).put((byte) 7).putLong(2).array(),
                GuestScalarFrameCodec.encode(List.of(1L, 2L)) }) {
            assertThrows(IllegalArgumentException.class,
                    () -> GuestScalarFrameCodec.decodeCallScalar(slot));
        }
    }
}
