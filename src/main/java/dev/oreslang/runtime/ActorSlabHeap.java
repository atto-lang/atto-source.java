package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Bounded, size-class slab allocator for one actor incarnation: the Java twin
 * of atto-source.llvm {@code runtime/ActorSlabHeap.hpp}, atto-source.rs
 * {@code src/actor_slab_heap.rs} and atto-source.net {@code ActorSlabHeap.cs}.
 *
 * <p>Actor object bytes live in one off-heap direct buffer, so objects add no
 * per-object Java allocations. Page metadata is a handful of primitive arrays
 * sized by page count, not object count. Guest references are 4-byte
 * {@code int} words on every JVM, independent of compressed oops:
 * <ul>
 *   <li><b>Scaled8-plus1 Ref32 (historically Offset32)</b> = {@code offset / 8 + 1} (the cross-backend word): no
 *   per-object metadata, for compiler-proven actor-local lifetimes. Rejects
 *   null, interior, unallocated and freed words, not ABA or foreign heap
 *   identity. Raw free cannot release a Handle32-owned allocation.</li>
 *   <li><b>Handle32</b> = {@code (generation << slotBits) | (slot + 1)} through
 *   an 8-byte table entry: capacity-sized slot bits, FIFO reuse, exhausted
 *   slots quarantined, never wrapped.</li>
 * </ul>
 * Allocation decisions mirror the other backends exactly, so
 * {@link #goldenScriptV1()} must reproduce the shared fixture
 * {@code contracts/actor-slab-heap/v1/actor_slab_heap_golden_v1.txt}. Words are
 * unsigned 32-bit values carried in {@code int}. Memory is committed in
 * granules up to a budget; growth copies into a larger buffer, and references
 * are offsets, so they stay valid. Every failure returns a status and leaves
 * the heap unchanged. Single owner: the actor turn. Not thread-safe. A direct
 * buffer limits one actor heap to 2 GiB.
 */
public final class ActorSlabHeap implements AutoCloseable {
    public static final int PAGE_BYTES = 4096;
    public static final int HEADER_BYTES = 64;
    public static final int MAX_SMALL = 2048;
    public static final int MAX_ALIGNMENT = 64;
    private static final int[] CLASS_BYTES = {
        16, 32, 48, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512,
        640, 768, 896, 1024, 1280, 1536, 1792, 2048,
    };
    private static final int CLASSES = CLASS_BYTES.length;
    private static final int BITMAP_BITS = (HEADER_BYTES - 16) * 8;
    private static final int NONE = 0;
    // Internal table state; never part of a public Handle32 word.
    private static final int HANDLE_LIVE = 1 << 31;
    private static final long MAX_SPAN = Integer.MAX_VALUE & ~(long) (PAGE_BYTES - 1); // direct buffer limit

    public enum Status { OK, OUT_OF_MEMORY, BUDGET_EXCEEDED, INVALID_SIZE, INVALID_ALIGNMENT, INVALID_REF,
        STALE_HANDLE, HANDLE_TABLE_FULL, INVALID_CONFIG, RETIRED }

    // Cache the enum lookup once; Status.values() would clone an array per failure.
    private static final Status[] STATUS_VALUES = Status.values();

    /** Internal host result: high 32 bits = status ordinal; low 32 bits = exact word.
     * Not a guest or wire ABI. Decode only values returned by this allocator.
     */
    public static Status packedStatus(long result) { return STATUS_VALUES[(int) (result >>> 32)]; }
    public static int packedWord(long result) { return (int) result; }
    private static long pack(Status status, int word) {
        return ((long) status.ordinal() << 32) | Integer.toUnsignedLong(word);
    }
    private static Result unpack(long result) { return new Result(packedStatus(result), packedWord(result)); }

    /** Result word for allocate/resolve: valid only when {@code status == OK}. */
    public record Result(Status status, int word) {
        public boolean ok() { return status == Status.OK; }
    }

    private static final byte UNUSED = 0, SMALL = 1, LARGE = 2, LARGE_TAIL = 3, FREE = 4, FREE_TAIL = 5, META = 6;

    private ByteBuffer mem = ByteBuffer.allocateDirect(0).order(ByteOrder.LITTLE_ENDIAN);
    private int committed;
    private final int reserve, budget, granule, maxPages;
    private int pageSlots, highWater, freeRuns;
    // Page metadata as parallel primitive arrays (per page, never per object).
    private byte[] kind = new byte[0], cls = new byte[0];
    private short[] live = new short[0], freeHead = new short[0], bump = new short[0];
    private int[] prev = new int[0], next = new int[0], run = new int[0];
    private long[] bitmap = new long[0]; // BITMAP_BITS / 64 words per page
    // Only mixed Handle32 heaps need the second page-indexed ownership bitmap.
    private final boolean tracksHandleOwnership;
    private final boolean fixedOwnershipMetadata;
    private long[] handleOwned = new long[0];
    private final int[] partial = new int[CLASSES];
    private int handleBase, handleCapacity, slotBits, maxGen, freeSlotHead, freeSlotTail, quarantined;
    private boolean retired;
    private long liveObjects, liveBlockBytes, livePages, freePages, metadataBytes;

    public ActorSlabHeap(long reserveBytes, long budgetBytes) { this(reserveBytes, budgetBytes, 64 * 1024, 0, 0); }

    public ActorSlabHeap(long reserveBytes, long budgetBytes, int commitGranule, int handleCapacity, int handleGenerationBits) {
        this(reserveBytes, budgetBytes, commitGranule, handleCapacity, handleGenerationBits, Long.MAX_VALUE);
    }

    /** Separate conservative cap for the ownership bitmap payload, not guest committed memory. */
    public ActorSlabHeap(long reserveBytes, long budgetBytes, int commitGranule, int handleCapacity,
                         int handleGenerationBits, long ownershipMetadataBudget) {
        this(reserveBytes, budgetBytes, commitGranule, handleCapacity, handleGenerationBits, ownershipMetadataBudget, false);
    }

    /** Fixed mode allocates the entire sidecar once, eliminating replacement bitmap peaks. */
    public ActorSlabHeap(long reserveBytes, long budgetBytes, int commitGranule, int handleCapacity,
                         int handleGenerationBits, long ownershipMetadataBudget, boolean fixedOwnershipMetadata) {
        long reserveL = reserveBytes / PAGE_BYTES * PAGE_BYTES;
        if (reserveL == 0 || budgetBytes <= 0 || budgetBytes > reserveL || reserveL > MAX_SPAN)
            throw new IllegalArgumentException("invalid actor slab heap configuration");
        tracksHandleOwnership = handleCapacity != 0;
        this.fixedOwnershipMetadata = fixedOwnershipMetadata;
        reserve = (int) reserveL;
        budget = (int) budgetBytes;
        granule = Math.max(commitGranule, PAGE_BYTES) / PAGE_BYTES * PAGE_BYTES;
        maxPages = reserve / PAGE_BYTES;
        metadataBytes = maxPages;
        if (ownershipMetadataBudget < 0 || ownershipMetadataReservationBytes() > ownershipMetadataBudget)
            throw new IllegalArgumentException("handle ownership metadata budget exceeded");
        if (tracksHandleOwnership && fixedOwnershipMetadata)
            handleOwned = new long[maxPages * (BITMAP_BITS / 64)];
        if (handleCapacity != 0) {
            Status s = initHandles(handleCapacity, handleGenerationBits);
            if (s != Status.OK) throw new IllegalArgumentException("invalid Handle32 profile: " + s);
        }
    }

    private Status initHandles(int capacity, int genBitsCfg) {
        if (capacity < 0) return Status.INVALID_CONFIG;
        int bits = 0;
        while ((1L << bits) <= Integer.toUnsignedLong(capacity)) bits++;
        if (bits >= 31) return Status.INVALID_CONFIG;
        int genBits = 32 - bits;
        if (genBitsCfg != 0) {
            if (genBitsCfg < 2 || genBitsCfg > genBits) return Status.INVALID_CONFIG;
            genBits = genBitsCfg;
        }
        int count = (int) (((long) capacity * 8 + HEADER_BYTES + PAGE_BYTES - 1) / PAGE_BYTES);
        long taken = takePages(count);
        if (taken < 0) return STATUS_VALUES[(int) -taken];
        int first = (int) taken;
        resetPage(first);
        kind[first] = META;
        run[first] = count;
        for (int p = 1; p < count; p++) kind[first + p] = LARGE_TAIL;
        handleBase = first * PAGE_BYTES + HEADER_BYTES;
        handleCapacity = capacity;
        slotBits = bits;
        maxGen = (int) ((1L << genBits) - 1);
        for (int i = 0; i < capacity; i++) writeEntry(i, i + 1 < capacity ? i + 2 : NONE, 1);
        freeSlotHead = 1;
        freeSlotTail = capacity;
        metadataBytes += (long) count * PAGE_BYTES;
        livePages += count;
        return Status.OK;
    }

    public long liveObjects() { return liveObjects; }
    public long livePages() { return livePages; }
    public long freePages() { return freePages; }
    public long committedBytes() { return committed; }
    public long liveBlockBytes() { return liveBlockBytes; }
    public long metadataBytes() { return metadataBytes; }
    /** Worst-case sidecar payload reservation; excludes Java array headers and GC overhead. */
    public long ownershipMetadataReservationBytes() {
        return retired || !tracksHandleOwnership ? 0 : (long) maxPages * (BITMAP_BITS / 8);
    }
    /** Current sidecar array payload (not a process RSS measurement). */
    public long ownershipMetadataBytes() { return (long) handleOwned.length * Long.BYTES; }
    public int quarantinedHandles() { return quarantined; }
    public int handleSlotBits() { return slotBits; }
    public int handleMaxGeneration() { return maxGen; }

    // ---- memory -------------------------------------------------------------
    private Status commitThrough(long end) {
        if (end <= committed) return Status.OK;
        if (end > reserve) return Status.OUT_OF_MEMORY;
        long target = Math.min((end + granule - 1) / granule * granule, reserve);
        if (target > budget) {
            if (end > budget) return Status.BUDGET_EXCEEDED;
            target = budget;
        }
        ByteBuffer grown;
        try {
            grown = ByteBuffer.allocateDirect((int) target).order(ByteOrder.LITTLE_ENDIAN);
        } catch (OutOfMemoryError e) {
            return Status.OUT_OF_MEMORY; // old buffer untouched
        }
        grown.put(0, mem, 0, committed);
        mem = grown;
        committed = (int) target;
        return Status.OK;
    }

    private void ensurePageSlots(int needed) {
        if (needed <= pageSlots) return;
        int slots = Math.min(Math.max(needed, pageSlots * 2), maxPages);
        kind = java.util.Arrays.copyOf(kind, slots);
        cls = java.util.Arrays.copyOf(cls, slots);
        live = java.util.Arrays.copyOf(live, slots);
        freeHead = java.util.Arrays.copyOf(freeHead, slots);
        bump = java.util.Arrays.copyOf(bump, slots);
        prev = java.util.Arrays.copyOf(prev, slots);
        next = java.util.Arrays.copyOf(next, slots);
        run = java.util.Arrays.copyOf(run, slots);
        bitmap = java.util.Arrays.copyOf(bitmap, slots * (BITMAP_BITS / 64));
        if (tracksHandleOwnership && !fixedOwnershipMetadata)
            handleOwned = java.util.Arrays.copyOf(handleOwned, slots * (BITMAP_BITS / 64));
        pageSlots = slots;
    }

    private void resetPage(int p) {
        kind[p] = UNUSED; cls[p] = 0; live[p] = 0; freeHead[p] = 0; bump[p] = 0;
        prev[p] = NONE; next[p] = NONE; run[p] = 0;
        java.util.Arrays.fill(bitmap, p * (BITMAP_BITS / 64), (p + 1) * (BITMAP_BITS / 64), 0L);
        if (tracksHandleOwnership)
            java.util.Arrays.fill(handleOwned, p * (BITMAP_BITS / 64), (p + 1) * (BITMAP_BITS / 64), 0L);
    }

    /** First page index, or a negative {@code -Status.ordinal()} on failure. */
    private long takePages(int count) {
        for (int link = freeRuns; link != NONE; link = next[link - 1]) {
            int head = link - 1;
            int have = run[head];
            if (have < count) continue;
            unlinkFreeRun(head);
            if (have > count) pushFreeRun(head + count, have - count);
            freePages -= count;
            return head;
        }
        if (count > maxPages - highWater) return -Status.OUT_OF_MEMORY.ordinal();
        Status s = commitThrough((long) (highWater + count) * PAGE_BYTES);
        if (s != Status.OK) return -s.ordinal();
        ensurePageSlots(highWater + count);
        int first = highWater;
        highWater += count;
        return first;
    }

    private void pushFreeRun(int first, int count) {
        int after = first + count;
        if (after < highWater && kind[after] == FREE) {
            int more = run[after];
            unlinkFreeRun(after);
            count += more;
        }
        resetPage(first);
        kind[first] = FREE;
        run[first] = count;
        next[first] = freeRuns;
        for (int p = 1; p < count; p++) kind[first + p] = FREE_TAIL;
        if (freeRuns != NONE) prev[freeRuns - 1] = first + 1;
        freeRuns = first + 1;
    }

    private void unlinkFreeRun(int first) {
        int pv = prev[first], nx = next[first];
        if (pv != NONE) next[pv - 1] = nx; else freeRuns = nx;
        if (nx != NONE) prev[nx - 1] = pv;
        kind[first] = UNUSED;
    }

    private void partialPush(int c, int index) {
        int head = partial[c];
        prev[index] = NONE;
        next[index] = head;
        if (head != NONE) prev[head - 1] = index + 1;
        partial[c] = index + 1;
    }

    private void partialRemove(int c, int index) {
        int pv = prev[index], nx = next[index];
        if (pv != NONE) next[pv - 1] = nx; else partial[c] = nx;
        if (nx != NONE) prev[nx - 1] = pv;
        prev[index] = NONE;
        next[index] = NONE;
    }

    private boolean bit(int p, int i) { return ((bitmap[p * (BITMAP_BITS / 64) + (i >>> 6)] >>> (i & 63)) & 1L) == 1L; }
    private void setBit(int p, int i, boolean on) {
        int w = p * (BITMAP_BITS / 64) + (i >>> 6);
        if (on) bitmap[w] |= 1L << (i & 63); else bitmap[w] &= ~(1L << (i & 63));
    }
    private static int blocksInPage(int size) { return Math.min((PAGE_BYTES - HEADER_BYTES) / size, BITMAP_BITS); }
    private static int classFor(long bytes, long align) {
        for (int c = 0; c < CLASSES; c++) if (CLASS_BYTES[c] >= bytes && CLASS_BYTES[c] % align == 0) return c;
        return -1;
    }
    private void zero(int at, int len) {
        for (int i = 0; i < len; i++) mem.put(at + i, (byte) 0);
    }
    private static int encode(int offset) { return offset / 8 + 1; } // offset < 2 GiB: always fits

    // ---- Offset32 -----------------------------------------------------------
    public Result allocate(long bytes, long align) { return unpack(allocatePacked(bytes, align)); }

    /** Primitive result for the warmed actor-owned allocation path. */
    public long allocatePacked(long bytes, long align) {
        if (retired) return pack(Status.RETIRED, 0);
        if (bytes <= 0) return pack(Status.INVALID_SIZE, 0);
        if (align <= 0 || (align & (align - 1)) != 0 || align > MAX_ALIGNMENT) return pack(Status.INVALID_ALIGNMENT, 0);
        align = Math.max(align, 8);
        int c = bytes <= MAX_SMALL ? classFor(bytes, align) : -1;
        if (c < 0) return allocateLargePacked(bytes);
        int index;
        if (partial[c] != NONE) {
            index = partial[c] - 1;
        } else {
            long taken = takePages(1);
            if (taken < 0) return pack(STATUS_VALUES[(int) -taken], 0);
            index = (int) taken;
            resetPage(index);
            kind[index] = SMALL;
            cls[index] = (byte) c;
            partialPush(c, index);
            metadataBytes += HEADER_BYTES;
            livePages += 1;
        }
        int size = CLASS_BYTES[c];
        int pageBase = index * PAGE_BYTES + HEADER_BYTES;
        int block;
        if (freeHead[index] != 0) {
            block = Short.toUnsignedInt(freeHead[index]) - 1;
            freeHead[index] = mem.getShort(pageBase + block * size);
        } else {
            block = Short.toUnsignedInt(bump[index]);
            bump[index] = (short) (block + 1);
        }
        setBit(index, block, true);
        live[index] = (short) (Short.toUnsignedInt(live[index]) + 1);
        if (freeHead[index] == 0 && Short.toUnsignedInt(bump[index]) == blocksInPage(size)) partialRemove(c, index);
        int offset = pageBase + block * size;
        zero(offset, size);
        liveBlockBytes += size;
        liveObjects += 1;
        return pack(Status.OK, encode(offset));
    }

    private long allocateLargePacked(long bytes) {
        if (bytes > reserve) return pack(Status.OUT_OF_MEMORY, 0);
        int count = (int) ((bytes + HEADER_BYTES + PAGE_BYTES - 1) / PAGE_BYTES);
        long taken = takePages(count);
        if (taken < 0) return pack(STATUS_VALUES[(int) -taken], 0);
        int first = (int) taken;
        resetPage(first);
        kind[first] = LARGE;
        run[first] = count;
        for (int p = 1; p < count; p++) kind[first + p] = LARGE_TAIL;
        int payload = count * PAGE_BYTES - HEADER_BYTES;
        int offset = first * PAGE_BYTES + HEADER_BYTES;
        zero(offset, payload);
        metadataBytes += HEADER_BYTES;
        livePages += count;
        liveBlockBytes += payload;
        liveObjects += 1;
        return pack(Status.OK, encode(offset));
    }

    /** Scaled8-plus1 geometry only: -1 means invalid. Not allocation authority.
     * The theoretical encoding span is distinct from the direct-buffer limit.
     */
    static long checkedRegionOffset(int word, long regionBytes, long accessBytes) {
        if (word == 0 || regionBytes < 0 || regionBytes > 0xffffffffL * 8L || accessBytes <= 0) return -1;
        long offset = (Integer.toUnsignedLong(word) - 1L) * 8L;
        return offset < regionBytes && accessBytes <= regionBytes - offset ? offset : -1;
    }

    /** Usable bytes, or a negative status ordinal; never allocates a location array. */
    private int locate(int word) {
        if (retired) return -Status.RETIRED.ordinal();
        long offset = checkedRegionOffset(word, reserve, 1);
        if (offset < 0) return -Status.INVALID_REF.ordinal();
        int index = (int) (offset / PAGE_BYTES);
        int within = (int) (offset % PAGE_BYTES);
        if (index >= highWater || within < HEADER_BYTES) return -Status.INVALID_REF.ordinal();
        if (kind[index] == SMALL) {
            int size = CLASS_BYTES[cls[index]];
            if ((within - HEADER_BYTES) % size != 0) return -Status.INVALID_REF.ordinal();
            int block = (within - HEADER_BYTES) / size;
            if (block >= Short.toUnsignedInt(bump[index]) || !bit(index, block))
                return -Status.INVALID_REF.ordinal();
            return size;
        }
        if (kind[index] == LARGE && within == HEADER_BYTES) // META is never an object
            return run[index] * PAGE_BYTES - HEADER_BYTES;
        return -Status.INVALID_REF.ordinal();
    }

    // Caller has already validated that word identifies a live object.
    private int ownershipBit(int offset) {
        int page = offset / PAGE_BYTES;
        int block = kind[page] == LARGE ? 0
                : (offset % PAGE_BYTES - HEADER_BYTES) / CLASS_BYTES[cls[page]];
        return page * BITMAP_BITS + block;
    }
    private boolean isHandleOwned(int offset) {
        if (!tracksHandleOwnership) return false;
        int bit = ownershipBit(offset);
        return (handleOwned[bit >>> 6] & (1L << (bit & 63))) != 0;
    }
    private void setHandleOwned(int offset, boolean owned) {
        int bit = ownershipBit(offset);
        long mask = 1L << (bit & 63);
        if (owned) handleOwned[bit >>> 6] |= mask;
        else handleOwned[bit >>> 6] &= ~mask;
    }

    public Status free(int word) { return freeInternal(word, false); }

    private Status freeInternal(int word, boolean viaHandle) {
        int usable = locate(word);
        if (usable < 0) return STATUS_VALUES[-usable];
        int offset = (int) ((Integer.toUnsignedLong(word) - 1) * 8);
        if (isHandleOwned(offset) != viaHandle) return Status.INVALID_REF;
        if (viaHandle) setHandleOwned(offset, false);
        int index = offset / PAGE_BYTES;
        int block = kind[index] == LARGE ? run[index] : (offset % PAGE_BYTES - HEADER_BYTES) / usable;
        if (kind[index] == LARGE) {
            zero(index * PAGE_BYTES + HEADER_BYTES, usable);
            pushFreeRun(index, block);
            freePages += block;
            livePages -= block;
            metadataBytes -= HEADER_BYTES;
            liveBlockBytes -= usable;
            liveObjects -= 1;
            return Status.OK;
        }
        int size = usable;
        int addr = index * PAGE_BYTES + HEADER_BYTES + block * size;
        zero(addr, size);
        boolean wasFull = freeHead[index] == 0 && Short.toUnsignedInt(bump[index]) == blocksInPage(size);
        setBit(index, block, false);
        live[index] = (short) (Short.toUnsignedInt(live[index]) - 1);
        liveBlockBytes -= size;
        liveObjects -= 1;
        if (live[index] == 0) {
            if (!wasFull) partialRemove(cls[index], index);
            pushFreeRun(index, 1);
            freePages += 1;
            livePages -= 1;
            metadataBytes -= HEADER_BYTES;
            return Status.OK;
        }
        mem.putShort(addr, freeHead[index]);
        freeHead[index] = (short) (block + 1);
        if (wasFull) partialPush(cls[index], index);
        return Status.OK;
    }

    /** Checked copy-out; {@code length} must fit the live block. */
    public Status read(int word, byte[] into, int length) {
        int usable = locate(word);
        if (usable < 0) return STATUS_VALUES[-usable];
        if (length < 0 || length > usable || length > into.length) return Status.INVALID_SIZE;
        mem.get((int) ((Integer.toUnsignedLong(word) - 1) * 8), into, 0, length);
        return Status.OK;
    }

    /** Checked copy-in; {@code length} must fit the live block. */
    public Status write(int word, byte[] from, int length) {
        int usable = locate(word);
        if (usable < 0) return STATUS_VALUES[-usable];
        if (length < 0 || length > usable || length > from.length) return Status.INVALID_SIZE;
        mem.put((int) ((Integer.toUnsignedLong(word) - 1) * 8), from, 0, length);
        return Status.OK;
    }

    // ---- Handle32 -----------------------------------------------------------
    private int entryWord(int slot) { return mem.getInt(handleBase + slot * 8); }
    private int entryGen(int slot) { return mem.getInt(handleBase + slot * 8 + 4); }
    private void writeEntry(int slot, int word, int gen) {
        mem.putInt(handleBase + slot * 8, word);
        mem.putInt(handleBase + slot * 8 + 4, gen);
    }

    public Result allocateHandle(long bytes, long align) { return unpack(allocateHandlePacked(bytes, align)); }

    /** Primitive handle allocation result; no Result object on the warmed path. */
    public long allocateHandlePacked(long bytes, long align) {
        if (retired) return pack(Status.RETIRED, 0);
        if (handleCapacity == 0 || freeSlotHead == NONE) return pack(Status.HANDLE_TABLE_FULL, 0);
        long obj = allocatePacked(bytes, align);
        if (packedStatus(obj) != Status.OK) return obj;
        int slot = freeSlotHead - 1;
        int nx = entryWord(slot), gen = entryGen(slot);
        freeSlotHead = nx;
        if (nx == NONE) freeSlotTail = NONE;
        int word = packedWord(obj);
        setHandleOwned((int) ((Integer.toUnsignedLong(word) - 1) * 8), true);
        writeEntry(slot, word, gen | HANDLE_LIVE);
        return pack(Status.OK, (gen << slotBits) | (slot + 1));
    }

    // Host authority is separate from the four-byte storage word. One issuer
    // object per heap; no reference to the backing heap is retained by a ticket.
    private final Object handleIssuer = new Object();
    public static final class ScopedHandle {
        private final Object issuer;
        private int word;
        private ScopedHandle(Object issuer, int word) { this.issuer = issuer; this.word = word; }
        public int word() { return word; }
    }
    public record ScopedResult(Status status, ScopedHandle handle) {}
    public ScopedResult allocateScopedHandle(long bytes, long align) {
        // Preallocate the envelope and success result before mutation.
        ScopedHandle ticket = new ScopedHandle(handleIssuer, 0);
        ScopedResult success = new ScopedResult(Status.OK, ticket);
        long result = allocateHandlePacked(bytes, align);
        if (packedStatus(result) != Status.OK) return new ScopedResult(packedStatus(result), null);
        ticket.word = packedWord(result);
        return success;
    }
    public Result resolveScopedHandle(ScopedHandle handle) {
        if (retired) return new Result(Status.RETIRED, 0);
        if (handle == null || handle.issuer != handleIssuer) return new Result(Status.INVALID_REF, 0);
        return resolveHandle(handle.word);
    }
    public Status freeScopedHandle(ScopedHandle handle) {
        if (retired) return Status.RETIRED;
        if (handle == null || handle.issuer != handleIssuer) return Status.INVALID_REF;
        return freeHandle(handle.word);
    }

    public Result resolveHandle(int handle) { return unpack(resolveHandlePacked(handle)); }

    /** Primitive lookup result; does not allocate a Result object. */
    public long resolveHandlePacked(int handle) {
        if (retired) return pack(Status.RETIRED, 0);
        int slot1 = handle & ((1 << slotBits) - 1);
        if (handleCapacity == 0 || slot1 == 0 || slot1 > handleCapacity) return pack(Status.INVALID_REF, 0);
        int w = entryWord(slot1 - 1), gen = entryGen(slot1 - 1);
        if ((gen & HANDLE_LIVE) == 0 || (handle >>> slotBits) != (gen & ~HANDLE_LIVE) || w == 0)
            return pack(Status.STALE_HANDLE, 0);
        if (locate(w) < 0 || !isHandleOwned((int) ((Integer.toUnsignedLong(w) - 1) * 8)))
            return pack(Status.STALE_HANDLE, 0);
        return pack(Status.OK, w);
    }

    public Status freeHandle(int handle) {
        long r = resolveHandlePacked(handle);
        if (packedStatus(r) != Status.OK) return packedStatus(r);
        Status s = freeInternal(packedWord(r), true);
        if (s != Status.OK) return s;
        int slot = (handle & ((1 << slotBits) - 1)) - 1;
        int gen = entryGen(slot) & ~HANDLE_LIVE;
        if (gen == maxGen) {
            writeEntry(slot, NONE, 0); // quarantine: never wrap, never reuse
            quarantined++;
            return Status.OK;
        }
        writeEntry(slot, NONE, gen + 1);
        if (freeSlotTail != NONE) writeEntry(freeSlotTail - 1, slot + 1, entryGen(freeSlotTail - 1));
        else freeSlotHead = slot + 1;
        freeSlotTail = slot + 1;
        return Status.OK;
    }

    /** Actor STOP: scrub and drop the buffer. Idempotent. */
    @Override
    public void close() {
        if (!retired) zero(0, committed);
        mem = ByteBuffer.allocateDirect(0);
        committed = 0;
        handleOwned = new long[0];
        retired = true;
        liveObjects = liveBlockBytes = livePages = freePages = metadataBytes = 0;
    }

    /**
     * Cross-backend conformance script. Words per op: allocate → ref32 word;
     * free → 0; allocateHandle → handle word then its resolved word;
     * freeHandle → 1. Words are unsigned (compare with Integer.toUnsignedLong).
     */
    public static List<Integer> goldenScriptV1() {
        List<Integer> out = new ArrayList<>();
        try (ActorSlabHeap h = new ActorSlabHeap(16L << 20, 16L << 20, 64 * 1024, 64, 0)) {
            List<Integer> liveRefs = new ArrayList<>(), handles = new ArrayList<>();
            int[] lcg = {7};
            java.util.function.IntSupplier nextR = () -> { lcg[0] = lcg[0] * 1664525 + 1013904223; return lcg[0] >>> 8; };
            long[] sizes = {8, 16, 24, 40, 64, 100, 200, 512, 1000, 2048, 3000, 9000};
            long[] aligns = {8, 16, 32, 64};
            for (int op = 0; op < 2000; op++) {
                int v = Integer.remainderUnsigned(nextR.getAsInt(), 10);
                if (v <= 4) {
                    long size = sizes[Integer.remainderUnsigned(nextR.getAsInt(), 12)];
                    long align = aligns[Integer.remainderUnsigned(nextR.getAsInt(), 4)];
                    Result r = h.allocate(size, align);
                    if (!r.ok()) throw new IllegalStateException("golden allocate " + r.status());
                    out.add(r.word());
                    liveRefs.add(r.word());
                } else if ((v == 5 || v == 6) && !liveRefs.isEmpty()) {
                    int i = Integer.remainderUnsigned(nextR.getAsInt(), liveRefs.size());
                    if (h.free(liveRefs.get(i)) != Status.OK) throw new IllegalStateException("golden free");
                    liveRefs.set(i, liveRefs.get(liveRefs.size() - 1));
                    liveRefs.remove(liveRefs.size() - 1);
                    out.add(0);
                } else if (v == 7) {
                    Result x = h.allocateHandle(sizes[Integer.remainderUnsigned(nextR.getAsInt(), 6)], 8);
                    if (x.ok()) {
                        out.add(x.word());
                        out.add(h.resolveHandle(x.word()).word());
                        handles.add(x.word());
                    }
                } else if (v == 8 && !handles.isEmpty()) {
                    int i = Integer.remainderUnsigned(nextR.getAsInt(), handles.size());
                    if (h.freeHandle(handles.get(i)) != Status.OK) throw new IllegalStateException("golden freeHandle");
                    handles.set(i, handles.get(handles.size() - 1));
                    handles.remove(handles.size() - 1);
                    out.add(1);
                }
            }
        }
        return out;
    }

    /** Canonical status codes shared by every backend (golden v2). */
    public static int code(Status s) {
        return switch (s) {
            case OK -> 0;
            case OUT_OF_MEMORY -> 1;
            case BUDGET_EXCEEDED -> 2;
            case INVALID_SIZE -> 3;
            case INVALID_ALIGNMENT -> 4;
            case INVALID_REF -> 5;
            case STALE_HANDLE -> 6;
            case HANDLE_TABLE_FULL -> 7;
            case RETIRED -> 8;
            case INVALID_CONFIG -> 99;
        };
    }

    private static int fail(Status s) { return 0x8000_0000 | code(s); }

    private static void remember(List<Integer> v, int w) {
        v.add(w);
        if (v.size() > 8) v.remove(0);
    }

    private static void swapRemove(List<Integer> v, int i) {
        v.set(i, v.get(v.size() - 1));
        v.remove(v.size() - 1);
    }

    /**
     * Golden v2: failure paths and edge cases; same script as the C++
     * {@code tests/actor_slab_heap_golden_v2_test.cpp} (see it for the format).
     * Words are unsigned 32-bit values carried in {@code int}.
     */
    public static List<Integer> goldenScriptV2() {
        List<Integer> out = new ArrayList<>();
        try (ActorSlabHeap h = new ActorSlabHeap(256 * 1024, 128 * 1024, 16 * 1024, 8, 3)) {
            int[] lcg = {99};
            java.util.function.IntSupplier nextR = () -> { lcg[0] = lcg[0] * 1664525 + 1013904223; return lcg[0] >>> 8; };
            long[] sizes = {0, 1, 8, 16, 17, 33, 48, 63, 64, 65, 100, 127, 128, 129, 255, 256, 257, 500, 1000, 2047, 2048, 2049};
            long[] aligns = {1, 8, 16, 32, 64, 128, 3};
            long[] larges = {3000, 4033, 4032, 8000, 12000, 20000};
            List<Integer> live = new ArrayList<>(), freed = new ArrayList<>(),
                handles = new ArrayList<>(), freedHandles = new ArrayList<>();
            for (int op = 0; op < 3000; op++) {
                int v = Integer.remainderUnsigned(nextR.getAsInt(), 16);
                if (v <= 5) {
                    long s = sizes[Integer.remainderUnsigned(nextR.getAsInt(), 22)];
                    long a = aligns[Integer.remainderUnsigned(nextR.getAsInt(), 7)];
                    Result r = h.allocate(s, a);
                    if (r.ok()) { out.add(r.word()); live.add(r.word()); } else out.add(fail(r.status()));
                } else if (v <= 8) {
                    if (live.isEmpty()) continue;
                    int i = Integer.remainderUnsigned(nextR.getAsInt(), live.size());
                    int w = live.get(i);
                    Status st = h.free(w);
                    out.add(st == Status.OK ? 0 : fail(st));
                    swapRemove(live, i);
                    remember(freed, w);
                } else if (v == 9) {
                    if (freed.isEmpty()) continue;
                    int w = freed.get(Integer.remainderUnsigned(nextR.getAsInt(), freed.size()));
                    Status st = h.free(w);
                    out.add(st == Status.OK ? 0 : fail(st));
                    if (st == Status.OK) { int i = live.indexOf(w); if (i >= 0) swapRemove(live, i); }
                } else if (v <= 11) {
                    Result x = h.allocateHandle(sizes[1 + Integer.remainderUnsigned(nextR.getAsInt(), 12)], 8);
                    if (x.ok()) { out.add(x.word()); handles.add(x.word()); } else out.add(fail(x.status()));
                } else if (v <= 13) {
                    if (handles.isEmpty()) continue;
                    int i = Integer.remainderUnsigned(nextR.getAsInt(), handles.size());
                    int w = handles.get(i);
                    Status st = h.freeHandle(w);
                    out.add(st == Status.OK ? 0 : fail(st));
                    swapRemove(handles, i);
                    remember(freedHandles, w);
                } else if (v == 14) {
                    if (freedHandles.isEmpty()) continue;
                    Result r = h.resolveHandle(freedHandles.get(Integer.remainderUnsigned(nextR.getAsInt(), freedHandles.size())));
                    out.add(r.ok() ? r.word() : fail(r.status()));
                } else {
                    Result r = h.allocate(larges[Integer.remainderUnsigned(nextR.getAsInt(), 6)], 8);
                    if (r.ok()) { out.add(r.word()); live.add(r.word()); } else out.add(fail(r.status()));
                }
            }
            out.add((int) h.liveObjects());
            out.add((int) h.livePages());
            out.add((int) h.freePages());
            out.add(h.quarantinedHandles());
            out.add((int) h.committedBytes());
        }
        return out;
    }
}
