package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import static org.junit.jupiter.api.Assertions.*;

final class ActorSlabStoragePlacementTest {
    private static final ActorSlabHeap.Status OK = ActorSlabHeap.Status.OK;

    @Test void fourByteReferencesAreActorRelativeNotGlobalIdentity() {
        try (var a = new ActorSlabHeap(65536,65536);
             var b = new ActorSlabHeap(65536,65536)) {
            int x=a.allocate(16,8).word(), y=b.allocate(16,8).word();
            assertNotEquals(0,x);
            assertEquals(x,y,"independent heaps may issue the same word");
            byte[] first=ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(17).array();
            byte[] second=ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(29).array();
            assertEquals(OK,a.write(x,first,8));
            assertEquals(OK,b.write(y,second,8));
            byte[] out=new byte[8];
            assertEquals(OK,a.read(x,out,8)); assertArrayEquals(first,out);
            assertEquals(OK,b.read(y,out,8)); assertArrayEquals(second,out);
            byte[] packed=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(x).array();
            assertEquals(4,packed.length);
            assertEquals(x,ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN).getInt());
            assertEquals((Integer.toUnsignedLong(x)-1)*8,ActorCompressed32Reference.decode(x));
            // Raw allocator words are not authenticated actor capabilities.
            // ActorNativeArenaCompressed32Test covers the runtime owner fence.
        }
    }

    @Test void offsetReuseNeedsLifetimeProofButHandleRejectsOldGeneration() {
        try (var heap = new ActorSlabHeap(65536,65536,4096,1,3)) {
            int anchor=heap.allocate(16,8).word();
            assertNotEquals(0,anchor);
            int old=heap.allocate(16,8).word();
            assertNotEquals(0,old);
            assertEquals(OK,heap.free(old));
            var reused=heap.allocate(16,8);
            assertTrue(reused.ok());
            assertEquals(old,reused.word(),"Offset32 has no generation; scope proof is mandatory");
            assertEquals(OK,heap.free(reused.word()));
            var first=heap.allocateHandle(16,8);
            assertTrue(first.ok());
            assertEquals(OK,heap.freeHandle(first.word()));
            var next=heap.allocateHandle(16,8);
            assertTrue(next.ok());
            assertNotEquals(first.word(),next.word());
            assertEquals(ActorSlabHeap.Status.STALE_HANDLE,heap.resolveHandle(first.word()).status());
            assertTrue(heap.resolveHandle(next.word()).ok());
            assertEquals(OK,heap.freeHandle(next.word()));
            assertEquals(OK,heap.free(anchor));
            assertEquals(0,heap.liveObjects());
        }
    }

    @Test void compressedWordRangeDoesNotOverrideActorAddressSpace() {
        long end=1L<<32;
        int maxAligned=ActorCompressed32Reference.encode(end-8);
        assertEquals(end-8,ActorCompressed32Reference.decodeChecked(Integer.toUnsignedLong(maxAligned),end,8));
        assertThrows(SecurityException.class,()->ActorCompressed32Reference.decodeChecked(Integer.toUnsignedLong(maxAligned),end,9));
        int beyond=ActorCompressed32Reference.encode(end);
        assertThrows(SecurityException.class,()->ActorCompressed32Reference.decodeChecked(Integer.toUnsignedLong(beyond),end,1));
        // Current direct-buffer slab implementation is narrower than the target u32 arena.
        assertThrows(IllegalArgumentException.class,()->new ActorSlabHeap(end,end));
    }
}
