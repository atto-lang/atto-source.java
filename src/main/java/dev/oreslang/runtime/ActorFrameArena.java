package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Objects;

/** Bounded host frame storage. Scheduler must authenticate physical access and quiescence. */
final class ActorFrameArena {
    static final int DEFAULT_MAX_FRAMES = 64;
    static final int DEFAULT_MAX_BYTES = 64 * 1024;
    static final class FrameRef {
        private final ActorFrameArena arena;
        private final ExecutionContext execution;
        private FrameRef(ActorFrameArena arena, ExecutionContext execution) {
            this.arena = arena; this.execution = execution;
        }
    }
    private record Frame(FrameRef ref, byte[] bytes) {
        Frame(FrameRef ref, int size) { this(ref, new byte[size]); }
    }
    private static final class Stack {
        final ArrayDeque<Frame> frames = new ArrayDeque<>();
        boolean suspended;
    }
    private final ExecutionContext.AllocationDomain owner;
    private final int maxFrames, maxBytes;
    private final IdentityHashMap<ExecutionContext, Stack> issued = new IdentityHashMap<>();
    private final long synchronousDomain;
    private long nextLogicalExecution = 1;
    private int frames, usedBytes, peakBytes;
    private boolean poisoned, retired;

    ActorFrameArena(ExecutionContext.AllocationDomain owner, int maxFrames, int maxBytes) {
        this.owner = Objects.requireNonNull(owner);
        if (owner.kind() != ExecutionContext.AllocationKind.ACTOR || maxFrames < 1 || maxFrames > 4096
                || maxBytes < 1 || maxBytes > (1 << 24)) throw new IllegalArgumentException("invalid arena quota/domain");
        this.maxFrames = maxFrames; this.maxBytes = maxBytes;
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
                || !issued.containsKey(parent)))
            throw new SecurityException("parent execution is not exactly issued in this arena");
        long parentExecution = parent == null ? 0 : parent.id().execution();
        requireExecutable();
        if (issued.size() == maxFrames || nextLogicalExecution == Long.MAX_VALUE) throw budget();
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
        if (s == null) throw new SecurityException("unissued or settled execution");
        return s;
    }
    private Stack top(ExecutionContext e, FrameRef f) {
        Stack s = stack(e);
        if (f == null || f.arena != this || f.execution != e) throw new SecurityException("foreign frame");
        if (s.frames.isEmpty() || s.frames.peekLast().ref != f) throw protocol();
        return s;
    }
    private static void bounds(Frame f, int offset, int length) {
        if (offset < 0 || length < 0 || offset > f.bytes.length || length > f.bytes.length - offset)
            throw new IndexOutOfBoundsException("frame bounds");
    }
    synchronized FrameRef push(ExecutionContext e, int size) {
        Stack s = stack(e); requireExecutable();
        if (s.suspended) throw protocol();
        if (size <= 0) throw new IllegalArgumentException("invalid frame size");
        if (frames == maxFrames || size > maxBytes - usedBytes) throw budget();
        FrameRef f = new FrameRef(this, e);
        s.frames.addLast(new Frame(f, size)); frames++; usedBytes += size; peakBytes = Math.max(peakBytes, usedBytes);
        return f;
    }
    synchronized void write(ExecutionContext e, FrameRef f, int offset, byte[] bytes) {
        Stack s = top(e, f); requireExecutable(); if (s.suspended) throw protocol();
        Frame frame = s.frames.peekLast(); Objects.requireNonNull(bytes); bounds(frame, offset, bytes.length);
        System.arraycopy(bytes, 0, frame.bytes, offset, bytes.length);
    }
    synchronized byte[] read(ExecutionContext e, FrameRef f, int offset, int length) {
        Stack s = top(e, f); requireExecutable(); if (s.suspended) throw protocol();
        Frame frame = s.frames.peekLast(); bounds(frame, offset, length); return Arrays.copyOfRange(frame.bytes, offset, offset + length);
    }
    synchronized void suspend(ExecutionContext e, FrameRef f) {
        Stack s = top(e, f); requireExecutable(); if (s.suspended) throw protocol(); s.suspended = true;
    }
    synchronized void resume(ExecutionContext e, FrameRef f) {
        Stack s = top(e, f); requireExecutable(); if (!s.suspended) throw protocol(); s.suspended = false;
    }
    private void clear(Frame f) { Arrays.fill(f.bytes, (byte) 0); frames--; usedBytes -= f.bytes.length; }
    synchronized void pop(ExecutionContext e, FrameRef f) {
        Stack s = top(e, f); if (s.suspended) throw protocol();
        clear(s.frames.removeLast()); if (s.frames.isEmpty()) issued.remove(e);
    }
    /** Trusted quiesced cleanup only; numeric lookalikes cannot settle issued executions. */
    synchronized void cancel(ExecutionContext e) {
        domain(e); Stack s = issued.remove(e); if (s == null) return;
        for (Frame f : s.frames) clear(f);
    }
    /** Caller must establish physical scheduler quiescence before invoking. */
    synchronized void retireQuiesced() {
        if (retired) return;
        for (Stack s : issued.values()) for (Frame f : s.frames) clear(f);
        issued.clear(); poisoned = true; retired = true;
    }
    synchronized int usedBytes() { return usedBytes; }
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
