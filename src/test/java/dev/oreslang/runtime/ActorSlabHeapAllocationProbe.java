package dev.oreslang.runtime;

import java.lang.management.ManagementFactory;
import com.sun.management.ThreadMXBean;
import static dev.oreslang.runtime.ActorSlabHeap.Status.*;
import static dev.oreslang.runtime.ActorSlabHeap.*;

/** Run in an isolated HotSpot JVM with -Xint; not a Native Image allocation receipt. */
public final class ActorSlabHeapAllocationProbe {
    private static long exercise(ActorSlabHeap heap, int count, byte[] bytes) {
        long checksum = 0;
        for (int i = 0; i < count; i++) {
            long allocated = heap.allocateHandlePacked(32, 8);
            if (packedStatus(allocated) != OK) throw new AssertionError("allocate");
            int handle = packedWord(allocated);
            long resolved = heap.resolveHandlePacked(handle);
            if (packedStatus(resolved) != OK) throw new AssertionError("resolve");
            int word = packedWord(resolved);
            if (heap.write(word, bytes, bytes.length) != OK ||
                    heap.read(word, bytes, bytes.length) != OK || heap.freeHandle(handle) != OK ||
                    packedStatus(heap.resolveHandlePacked(handle)) != STALE_HANDLE)
                throw new AssertionError("cycle");
            checksum += word;
        }
        return checksum;
    }

    public static void main(String[] args) {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean) ||
                !bean.isThreadAllocatedMemorySupported())
            throw new AssertionError("Thread allocation accounting is required");
        bean.setThreadAllocatedMemoryEnabled(true);
        long id = Thread.currentThread().threadId();
        byte[] bytes = new byte[32];
        try (ActorSlabHeap heap = new ActorSlabHeap(1 << 20, 1 << 20, 64 * 1024, 16, 0)) {
            exercise(heap, 2000, bytes);
            long before = bean.getThreadAllocatedBytes(id);
            long checksum = exercise(heap, 10000, bytes);
            long after = bean.getThreadAllocatedBytes(id);
            if (before < 0 || after != before || checksum != 5210000L || heap.liveObjects() != 0)
                throw new AssertionError("allocation/accounting mismatch: " + (after - before));
            System.out.println("SLAB_PACKED_JVM_PASS bytes=0 cycles=10000 checksum=" + checksum);
        }
    }
}
