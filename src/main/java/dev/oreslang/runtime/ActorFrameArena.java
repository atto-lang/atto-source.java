package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.IntFunction;

/** Bounded host frame storage. Scheduler must authenticate physical access and quiescence. */
final class ActorFrameArena {
    /**
     * One actor's frames over all of its tasks. Every source call that may wait is a
     * task with a frame, so this must stay far above the depth that
     * {@link LogicalStackQuota#heapFrames()} allows one call chain. Tail calls add a
     * frame but no depth. Frames in use are charged to the actor's heap limit.
     */
    static final int DEFAULT_MAX_FRAMES = 1 << 18;
    /** Room for that many 64-byte task frames. */
    static final int DEFAULT_MAX_BYTES = 1 << 24;
    static final class FrameRef {
        private final Object arenaIdentity;
        private final ExecutionContext execution;
        private FrameRef(Object arenaIdentity, ExecutionContext execution) {
            this.arenaIdentity = arenaIdentity; this.execution = execution;
        }
    }
    /** Where frame bytes live. Called only under this arena's lock, without reentry. */
    interface Storage {
        /** Returns zeroed storage of exactly this size. */
        Block allocate(int size);
    }
    interface Block {
        int size();
        void write(int offset, byte[] source);
        byte[] read(int offset, int length);
        /** Erases the contents if this storage can do so outside the actor's turn. */
        default void clear() { }
        /** Gives the storage back, once, after its charge was released. May run outside the actor's turn. */
        default void free() { }
    }
    private record ArrayBlock(byte[] bytes) implements Block {
        @Override public int size() { return bytes.length; }
        @Override public void write(int offset, byte[] source) { System.arraycopy(source, 0, bytes, offset, source.length); }
        @Override public byte[] read(int offset, int length) { return Arrays.copyOfRange(bytes, offset, offset + length); }
        @Override public void clear() { Arrays.fill(bytes, (byte) 0); }
    }
    private static Storage arrays(IntFunction<byte[]> allocator) {
        Objects.requireNonNull(allocator);
        return size -> {
            byte[] bytes = allocator.apply(size);
            return bytes == null ? null : new ArrayBlock(bytes);
        };
    }
    private record Frame(FrameRef ref, Block block, Frame previous) { }
    private static final class Stack {
        Frame top;
        boolean suspended;
        boolean denied;
    }
    // Leaf token: capabilities never retain the arena or other frame payloads.
    private final Object arenaIdentity = new Object();
    private final ExecutionContext.AllocationDomain owner;
    private final int maxFrames, maxBytes, maxIssuedExecutions;
    private final ActorChargeLedger ledger;
    private final LongConsumer runtimeCharge, runtimeRefund;
    private final Storage storage;
    private ExecutionContext pendingOwner;
    private int pendingBytes;
    private final IdentityHashMap<ExecutionContext, Stack> issued = new IdentityHashMap<>();
    private final long synchronousDomain;
    private long nextLogicalExecution = 1;
    private int frames, usedBytes, peakBytes;
    private boolean poisoned, retired;

    ActorFrameArena(ExecutionContext.AllocationDomain owner, int maxFrames, int maxBytes) {
        this(owner, maxFrames, maxBytes, new ActorChargeLedger(maxBytes), n -> {}, n -> {});
    }
    /** Budget callbacks must be fail-atomic, non-reentrant, and acquire only the runtime budget lock. */
    ActorFrameArena(ExecutionContext.AllocationDomain owner, int maxFrames, int maxBytes,
            ActorChargeLedger ledger, LongConsumer runtimeCharge, LongConsumer runtimeRefund) {
        this(owner, maxFrames, maxBytes, ledger, runtimeCharge, runtimeRefund, byte[]::new);
    }
    /** The mailbox bounds queued identities independently of physically allocated frames. */
    ActorFrameArena(ExecutionContext.AllocationDomain owner, int maxFrames, int maxBytes,
            ActorChargeLedger ledger, LongConsumer runtimeCharge, LongConsumer runtimeRefund,
            int queuedExecutionCapacity) {
        this(owner, maxFrames, maxBytes, ledger, runtimeCharge, runtimeRefund, arrays(byte[]::new),
                queuedExecutionCapacity);
    }
    /**
     * Frames in storage that carries its own charge, such as the actor heap.
     * This arena then counts only its own quota.
     */
    ActorFrameArena(ExecutionContext.AllocationDomain owner, int maxFrames, int maxBytes,
            Storage storage, int queuedExecutionCapacity) {
        this(owner, maxFrames, maxBytes, new ActorChargeLedger(maxBytes), n -> {}, n -> {},
                storage, queuedExecutionCapacity);
    }
    /** Trusted allocator must return a fresh zeroed exact-size array, without reentry. */
    ActorFrameArena(ExecutionContext.AllocationDomain owner, int maxFrames, int maxBytes,
            ActorChargeLedger ledger, LongConsumer runtimeCharge, LongConsumer runtimeRefund,
            IntFunction<byte[]> allocator) {
        this(owner, maxFrames, maxBytes, ledger, runtimeCharge, runtimeRefund, arrays(allocator), 0);
    }
    private ActorFrameArena(ExecutionContext.AllocationDomain owner, int maxFrames, int maxBytes,
            ActorChargeLedger ledger, LongConsumer runtimeCharge, LongConsumer runtimeRefund,
            Storage storage, int queuedExecutionCapacity) {
        this.owner = Objects.requireNonNull(owner);
        this.storage = Objects.requireNonNull(storage);
        this.ledger = Objects.requireNonNull(ledger);
        this.runtimeCharge = Objects.requireNonNull(runtimeCharge);
        this.runtimeRefund = Objects.requireNonNull(runtimeRefund);
        if (owner.kind() != ExecutionContext.AllocationKind.ACTOR || maxFrames < 1 || maxFrames > DEFAULT_MAX_FRAMES
                || maxBytes < 1 || maxBytes > DEFAULT_MAX_BYTES) throw new IllegalArgumentException("invalid arena quota/domain");
        if (queuedExecutionCapacity < 0) throw new IllegalArgumentException("invalid queued execution capacity");
        this.maxFrames = maxFrames; this.maxBytes = maxBytes;
        this.maxIssuedExecutions = Math.addExact(maxFrames, queuedExecutionCapacity);
        this.synchronousDomain = ExecutionContext.allocateRuntimeDomain();
    }
    ExecutionContext.AllocationDomain allocationDomain() { return owner; }
    synchronized ExecutionContext newSynchronousExecution() { return newActorTaskExecution(synchronousDomain); }
    synchronized ExecutionContext newActorTaskExecution(long schedulerDomain) {
        return newActorTaskExecution(schedulerDomain, null);
    }
    synchronized ExecutionContext newActorTaskExecution(long schedulerDomain, ExecutionContext parent) {
        if (schedulerDomain <= 0) throw new IllegalArgumentException("invalid scheduler domain");
        if (parent != null && (parent.id().runtimeDomain() != schedulerDomain
                || !issued.containsKey(parent) || issued.get(parent).denied))
            throw new SecurityException("parent execution is not exactly issued in this arena");
        long parentExecution = parent == null ? 0 : parent.id().execution();
        requireExecutable();
        if (issued.size() == maxIssuedExecutions || nextLogicalExecution == Long.MAX_VALUE) throw budget();
        ExecutionContext e = ExecutionContext.actor(schedulerDomain, nextLogicalExecution,
                owner.domain(), owner.owner(), owner.generation(), parentExecution, 0);
        issued.put(e, new Stack());
        nextLogicalExecution++;
        return e;
    }
    private BudgetExceeded budget() { poisoned = true; return new BudgetExceeded("actor frame quota exhausted"); }
    private IllegalStateException protocol() { poisoned = true; return new IllegalStateException("invalid frame protocol"); }
    private void requireExecutable() {
        if (retired) throw new IllegalStateException("retired actor frame arena");
        if (poisoned) throw new BudgetExceeded("poisoned actor frame arena");
    }
    private void domain(ExecutionContext e) {
        if (e == null || !owner.equals(e.allocationDomain())) throw new SecurityException("foreign actor frame domain");
    }
    private Stack stack(ExecutionContext e) {
        domain(e);
        Stack s = issued.get(e);
        if (s == null || s.denied) throw new SecurityException("unissued, denied or settled execution");
        return s;
    }
    private Stack top(ExecutionContext e, FrameRef f) {
        Stack s = stack(e);
        if (f == null || f.arenaIdentity != arenaIdentity || f.execution != e) throw new SecurityException("foreign frame");
        if (s.top == null || s.top.ref != f) throw protocol();
        return s;
    }
    private static void bounds(Frame f, int offset, int length) {
        if (offset < 0 || length < 0 || offset > f.block.size() || length > f.block.size() - offset)
            throw new IndexOutOfBoundsException("frame bounds");
    }
    /**
     * A fresh scheduler execution can fail before its first guest instruction.
     * Check the aggregate limits under the publication lock, before raw push
     * could poison the entire arena. The scheduler terminates the rejected
     * execution. Already suspended callers still own their charged frames
     * and must be able to unwind their defers on the authenticated carrier.
     */
    synchronized FrameRef admitSourceRoot(ExecutionContext e, int size) {
        Stack s = stack(e);
        requireExecutable();
        if (s.top != null || s.suspended) throw protocol();
        if (size <= 0) throw new IllegalArgumentException("invalid source root size");
        if (frames == maxFrames || size > maxBytes - usedBytes) {
            // An already issued ticket remains reserved until quiescence, but can
            // never acquire a frame or create children, even after a refund.
            s.denied = true;
            String limit = frames == maxFrames ? "frame count" : "frame bytes";
            throw new LogicalStackOverflowException("actor-source-task/" + limit, frames, frames, false);
        }
        return push(e, size);
    }

    synchronized FrameRef push(ExecutionContext e, int size) {
        return pushInitialized(e, size, null);
    }
    /** Reserve before payload allocation; publish only fully initialized frames. */
    synchronized FrameRef pushInitialized(ExecutionContext e, int size, byte[] prefix) {
        Stack s = stack(e); requireExecutable();
        if (s.suspended) throw protocol();
        if (size <= 0 || (prefix != null && prefix.length > size))
            throw new IllegalArgumentException("invalid frame size or prefix");
        if (frames == maxFrames || size > maxBytes - usedBytes) throw budget();
        ledger.reserve(ActorChargeLedger.Kind.FRAME, size, runtimeCharge);
        pendingOwner = e; pendingBytes = size;
        final Frame prepared;
        Block block = null;
        try {
            FrameRef f = new FrameRef(arenaIdentity, e);
            block = storage.allocate(size);
            if (block == null || block.size() != size) throw new IllegalStateException("invalid frame allocator result");
            if (prefix != null) block.write(0, prefix);
            prepared = new Frame(f, block, s.top);
        } catch (RuntimeException | Error failure) {
            // Refund before acknowledging a failed admission. A failed refund
            // retains a separate debt, with no published frame or guest authority.
            if (block != null) block.free();
            refundPending();
            throw failure;
        }
        s.top = prepared; frames++; usedBytes += size; peakBytes = Math.max(peakBytes, usedBytes);
        pendingOwner = null; pendingBytes = 0;
        return prepared.ref;
    }
    synchronized void write(ExecutionContext e, FrameRef f, int offset, byte[] bytes) {
        Stack s = top(e, f); requireExecutable(); if (s.suspended) throw protocol();
        Frame frame = s.top; Objects.requireNonNull(bytes); bounds(frame, offset, bytes.length);
        frame.block.write(offset, bytes);
    }
    synchronized byte[] read(ExecutionContext e, FrameRef f, int offset, int length) {
        Stack s = top(e, f); requireExecutable(); if (s.suspended) throw protocol();
        Frame frame = s.top; bounds(frame, offset, length); return frame.block.read(offset, length);
    }
    synchronized void suspend(ExecutionContext e, FrameRef f) {
        Stack s = top(e, f); requireExecutable(); if (s.suspended) throw protocol(); s.suspended = true;
    }
    synchronized void resume(ExecutionContext e, FrameRef f) {
        Stack s = top(e, f); requireExecutable(); if (!s.suspended) throw protocol(); s.suspended = false;
    }
    private void refundPending() {
        if (pendingBytes == 0) return;
        try {
            ledger.release(ActorChargeLedger.Kind.FRAME, pendingBytes, runtimeRefund);
        } catch (RuntimeException | Error failure) {
            poisoned = true;
            throw failure;
        }
        pendingBytes = 0; pendingOwner = null;
    }
    private void clearTop(Stack s) {
        Frame f = s.top;
        f.block.clear();
        try {
            ledger.release(ActorChargeLedger.Kind.FRAME, f.block.size(), runtimeRefund);
        } catch (RuntimeException | Error failure) {
            // Keep the frame linked and charged. No guest use after failure.
            poisoned = true;
            throw failure;
        }
        s.top = f.previous;
        frames--; usedBytes -= f.block.size();
        f.block.free();
    }
    synchronized void pop(ExecutionContext e, FrameRef f) {
        Stack s = top(e, f); if (s.suspended) throw protocol();
        clearTop(s); if (s.top == null) issued.remove(e);
    }
    /** Trusted quiesced cleanup only; numeric lookalikes cannot settle issued executions. */
    synchronized void cancel(ExecutionContext e) {
        domain(e); Stack s = issued.get(e); if (s == null) return;
        if (pendingOwner == e) refundPending();
        while (s.top != null) clearTop(s);
        issued.remove(e);
    }
    /** Caller must establish physical scheduler quiescence before invoking. */
    synchronized void retireQuiesced() {
        if (retired) return;
        poisoned = true;
        refundPending();
        for (Stack s : issued.values()) while (s.top != null) clearTop(s);
        issued.clear(); poisoned = true; retired = true;
    }
    synchronized int usedBytes() { return usedBytes; }
    synchronized int pendingBytes() { return pendingBytes; }
    synchronized int liveFrames() { return frames; }
    synchronized int peakBytes() { return peakBytes; }
    synchronized boolean isPoisoned() { return poisoned; }
    synchronized boolean isRetired() { return retired; }
    synchronized void poisonFromGuestGuard() { poisoned = true; }
    static final class BudgetExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;
        BudgetExceeded(String message) { super(message, null, false, false); }
    }
}
