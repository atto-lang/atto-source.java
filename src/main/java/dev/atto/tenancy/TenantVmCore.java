package dev.atto.tenancy;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/** {@code TenantVmCApi.h}, version 4. */
final class TenantVmCore {
    private static final int REQUIRED_API_VERSION = 4;
    private static final long LIMITS_BYTES = 64, USAGE_BYTES = 80; // OresVmCLimits, OresVmCUsage
    private static TenantVmCore current;

    private final Path path;
    private final SymbolLookup library;
    private final MethodHandle version, hostNew, guestLoad, openGuest, spawn, call, stopActor, beginShutdown, kill, waitClosed;
    private final MethodHandle hostFree, guestFree, vmFree, actorFree;
    private final MethodHandle queueNew, queueFree, queueClose, queueTake, start, turnEndFree;
    private final MethodHandle defaultLimits, usage;
    private final MethodHandle typesRead, typesFree, toFrame, fromFrame;

    /** One process has one core, because the core owns the process's fault handlers. */
    static synchronized TenantVmCore use(Path path) {
        if (!path.isAbsolute()) throw new IllegalArgumentException("the core's path must be absolute");
        Path normal = path.normalize();
        if (current == null) current = new TenantVmCore(normal);
        if (!current.path.equals(normal)) throw new IllegalStateException("this process already uses the core at " + current.path);
        return current;
    }

    private TenantVmCore(Path path) {
        this.path = path;
        library = SymbolLookup.libraryLookup(path, Arena.global());
        version = bind("api_version", FunctionDescriptor.of(JAVA_INT));
        int found;
        try {
            found = (int) version.invokeExact();
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
        if (found < REQUIRED_API_VERSION)
            throw new UnsupportedOperationException("libtenantvm has API version " + found + ", and " + REQUIRED_API_VERSION + " is needed");
        hostNew = bind("host_new", FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_INT));
        guestLoad = bind("guest_load", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
        openGuest = bind("open_guest_limited", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        defaultLimits = bind("default_limits", FunctionDescriptor.ofVoid(ADDRESS));
        usage = bind("usage", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        spawn = bind("spawn", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS));
        call = bind("call", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
        stopActor = bind("stop_actor", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        beginShutdown = bind("begin_shutdown", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        kill = bind("kill", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        waitClosed = bind("wait_closed", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        hostFree = bind("host_free", FunctionDescriptor.ofVoid(ADDRESS));
        guestFree = bind("guest_free", FunctionDescriptor.ofVoid(ADDRESS));
        vmFree = bind("vm_free", FunctionDescriptor.ofVoid(ADDRESS));
        actorFree = bind("actor_free", FunctionDescriptor.ofVoid(ADDRESS));
        queueNew = bind("queue_new", FunctionDescriptor.of(ADDRESS));
        queueFree = bind("queue_free", FunctionDescriptor.ofVoid(ADDRESS));
        queueClose = bind("queue_close", FunctionDescriptor.ofVoid(ADDRESS));
        queueTake = bind("queue_take", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
        start = bind("start", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG));
        turnEndFree = bind("turn_end_free", FunctionDescriptor.ofVoid(ADDRESS));
        typesRead = bind("types_read", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
        typesFree = bind("types_free", FunctionDescriptor.ofVoid(ADDRESS));
        toFrame = bind("to_frame", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS));
        fromFrame = bind("from_frame", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS));
    }

    private MethodHandle bind(String name, FunctionDescriptor type) {
        MemorySegment symbol = library.find("ores_vm_c_" + name)
                .orElseThrow(() -> new UnsatisfiedLinkError(path + " has no ores_vm_c_" + name));
        return Linker.nativeLinker().downcallHandle(symbol, type);
    }

    private static AssertionError unexpected(Throwable thrown) {
        if (thrown instanceof Error error) throw error;
        if (thrown instanceof RuntimeException exception) throw exception;
        return new AssertionError("a call into the tenant-VM core threw", thrown); // C cannot throw
    }

    /**
     * A native object. The C API forbids freeing one while a call uses it, and wants tenants and actors freed before
     * their host. So every call and every child holds a reference, and the last one to let go frees the object.
     */
    static final class Handle {
        private final MemorySegment raw;
        private final Handle parent;
        private final MethodHandle free;
        private int references = 1;
        private TurnQueue turns; // only of a host, and only once it has had an asynchronous turn

        /** Takes over the caller's reference to {@code parent}. */
        private Handle(MemorySegment raw, Handle parent, MethodHandle free) {
            this.raw = raw;
            this.parent = parent;
            this.free = free;
        }

        synchronized Handle acquire() {
            if (references == 0) throw new IllegalStateException("already closed");
            ++references;
            return this;
        }

        void release() {
            TurnQueue queue;
            synchronized (this) {
                if (--references != 0) return;
                queue = turns;
            }
            try {
                free.invokeExact(raw);
            } catch (Throwable thrown) {
                throw unexpected(thrown);
            }
            if (queue != null) queue.close(); // after the host, which ends every turn that still runs
            if (parent != null) parent.release();
        }

        private Handle root() {
            return parent == null ? this : parent.root();
        }
        private MemorySegment host() {
            return root().raw;
        }
        private synchronized TurnQueue turns(TenantVmCore core) {
            if (turns == null) turns = new TurnQueue(core);
            return turns;
        }
    }

    private static Handle own(MemorySegment raw, Handle parent, MethodHandle free) {
        if (raw.address() != 0) return new Handle(raw, parent, free);
        if (parent != null) parent.release();
        return null;
    }

    /** Each of the functions below that makes an object returns null if the core refused. */
    Handle hostNew(int carriers, int maxTenants) {
        try {
            return own((MemorySegment) hostNew.invokeExact(carriers, maxTenants), null, hostFree);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    Handle guestLoad(String file, String sha256) {
        try (Arena arena = Arena.ofConfined()) {
            return own((MemorySegment) guestLoad.invokeExact(arena.allocateFrom(file), arena.allocateFrom(sha256)), null, guestFree);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    TenantLimits defaultLimits() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment l = arena.allocate(LIMITS_BYTES, 8);
            defaultLimits.invokeExact(l);
            return new TenantLimits(l.get(JAVA_LONG, 0), l.get(JAVA_LONG, 8), l.get(JAVA_LONG, 16), l.get(JAVA_INT, 24), l.get(JAVA_INT, 28),
                    l.get(JAVA_INT, 32), l.get(JAVA_INT, 36), l.get(JAVA_INT, 40), l.get(JAVA_INT, 44), l.get(JAVA_INT, 48),
                    l.get(JAVA_INT, 52), l.get(JAVA_INT, 56), l.get(JAVA_INT, 60));
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    private static MemorySegment copy(TenantLimits l, Arena arena) {
        MemorySegment to = arena.allocate(LIMITS_BYTES, 8);
        long[] longs = {l.heapBytes(), l.maxQueuedBytes(), l.cpuBudgetMs()};
        int[] ints = {l.maxActors(), l.mailboxCapacity(), l.maxInflight(), l.maxParallelTurns(), l.maxPayloadBytes(), l.maxReplyBytes(),
                l.turnDeadlineMs(), l.restartBudget(), l.restartWindowMs(), l.restartBackoffMs()};
        MemorySegment.copy(longs, 0, to, JAVA_LONG, 0, longs.length);
        MemorySegment.copy(ints, 0, to, JAVA_INT, 24, ints.length);
        return to;
    }

    TenantUsage usage(Handle vm) {
        vm.acquire();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment to = arena.allocate(USAGE_BYTES, 8);
            TenantVmStatus status = TenantVmStatus.of((int) usage.invokeExact(vm.host(), vm.raw, to));
            if (status != TenantVmStatus.OK) throw new TenantVmException("cannot read the usage", status);
            long[] u = to.toArray(JAVA_LONG);
            return new TenantUsage(u[0], u[1], u[2], u[3], u[4], u[5], u[6], u[7], u[8], u[9]);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        } finally {
            vm.release();
        }
    }

    Handle openGuest(Handle host, String tenant, Handle guest, TenantLimits limits, TenantVmStatus[] status) {
        guest.acquire();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment code = arena.allocate(JAVA_INT), name = arena.allocateFrom(tenant);
            host.acquire(); // for the new tenant
            MemorySegment vm = (MemorySegment) openGuest.invokeExact(host.raw, name, guest.raw, copy(limits, arena), code);
            status[0] = TenantVmStatus.of(code.get(JAVA_INT, 0));
            return own(vm, host, vmFree);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        } finally {
            guest.release();
        }
    }

    Handle spawn(Handle vm, int kind, TenantVmStatus[] status) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment code = arena.allocate(JAVA_INT);
            vm.acquire(); // for the new actor
            MemorySegment actor = (MemorySegment) spawn.invokeExact(vm.host(), vm.raw, kind, code);
            status[0] = TenantVmStatus.of(code.get(JAVA_INT, 0));
            return own(actor, vm, actorFree);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    TenantActor.Turn call(Handle actor, byte[] input, int replyCapacity) {
        actor.acquire();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment from = arena.allocate(Math.max(1, input.length));
            MemorySegment.copy(input, 0, from, JAVA_BYTE, 0, input.length);
            MemorySegment to = arena.allocate(Math.max(1, replyCapacity));
            MemorySegment length = arena.allocate(JAVA_INT);
            TenantVmStatus status = TenantVmStatus.of((int) call.invokeExact(actor.host(), actor.raw, from, input.length, to, replyCapacity, length));
            int replyLength = length.get(JAVA_INT, 0);
            byte[] reply = new byte[status == TenantVmStatus.OK ? replyLength : 0];
            MemorySegment.copy(to, JAVA_BYTE, 0, reply, 0, reply.length);
            return new TenantActor.Turn(status, reply, replyLength);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        } finally {
            actor.release();
        }
    }

    /** One of the functions that write text or bytes, or a reason. */
    private interface Translation {
        int run(MemorySegment output, long capacity, MemorySegment length) throws Throwable;
    }

    // Calls the core, with more room if its output did not fit.
    private static byte[] output(Arena arena, Translation translation) throws Throwable {
        final int ok = 0, tooLong = 2;
        MemorySegment length = arena.allocate(JAVA_LONG);
        for (long capacity = 1024;; capacity = length.get(JAVA_LONG, 0)) {
            MemorySegment to = arena.allocate(capacity);
            int result = translation.run(to, capacity, length);
            if (result == tooLong) continue;
            byte[] made = to.asSlice(0, length.get(JAVA_LONG, 0)).toArray(JAVA_BYTE);
            if (result == ok) return made;
            throw new ValueRefusedException(new String(made, StandardCharsets.UTF_8));
        }
    }

    private static MemorySegment copy(byte[] input, Arena arena) {
        MemorySegment to = arena.allocate(Math.max(1, input.length));
        MemorySegment.copy(input, 0, to, JAVA_BYTE, 0, input.length);
        return to;
    }

    Handle typesRead(byte[] actorsJson, String sha256) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment from = copy(actorsJson, arena), digest = arena.allocateFrom(sha256), types = arena.allocate(ADDRESS);
            output(arena, (to, capacity, length) ->
                    (int) typesRead.invokeExact(from, (long) actorsJson.length, digest, types, to, capacity, length));
            return own(types.get(ADDRESS, 0), null, typesFree);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    /** {@code type} is null if the value says enough. */
    byte[] toFrame(Handle types, int kind, String type, byte[] json) {
        types.acquire();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment from = copy(json, arena), name = type == null ? MemorySegment.NULL : arena.allocateFrom(type);
            return output(arena, (to, capacity, length) ->
                    (int) toFrame.invokeExact(types.raw, kind, name, from, (long) json.length, to, capacity, length));
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        } finally {
            types.release();
        }
    }

    byte[] fromFrame(Handle types, int kind, byte[] frame) {
        types.acquire();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment from = copy(frame, arena);
            return output(arena, (to, capacity, length) ->
                    (int) fromFrame.invokeExact(types.raw, kind, from, (long) frame.length, to, capacity, length));
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        } finally {
            types.release();
        }
    }

    CompletableFuture<TenantActor.Turn> callAsync(TenantActor actor, Handle handle, byte[] input) {
        handle.acquire();
        try {
            return handle.root().turns(this).start(actor, handle, input);
        } finally {
            handle.release();
        }
    }

    // For TurnQueue.
    MemorySegment queueNew() {
        try {
            MemorySegment queue = (MemorySegment) queueNew.invokeExact();
            if (queue.address() == 0) throw new OutOfMemoryError("no queue for asynchronous turns");
            return queue;
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    TenantVmStatus start(Handle actor, byte[] input, MemorySegment queue, long token) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment from = arena.allocate(Math.max(1, input.length));
            MemorySegment.copy(input, 0, from, JAVA_BYTE, 0, input.length);
            return TenantVmStatus.of((int) start.invokeExact(actor.host(), actor.raw, from, input.length, queue, token));
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    int queueTake(MemorySegment queue, MemorySegment ends, int capacity) {
        try {
            return (int) queueTake.invokeExact(queue, ends, capacity);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    void queueClose(MemorySegment queue) { run(queueClose, queue); }
    void queueFree(MemorySegment queue) { run(queueFree, queue); }
    void turnEndFree(MemorySegment end) { run(turnEndFree, end); }

    private static void run(MethodHandle function, MemorySegment argument) {
        try {
            function.invokeExact(argument);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        }
    }

    TenantVmStatus stopActor(Handle actor) { return TenantVmStatus.of(request(stopActor, actor)); }
    TenantVmStatus beginShutdown(Handle vm) { return TenantVmStatus.of(request(beginShutdown, vm)); }
    TenantVmStatus kill(Handle vm) { return TenantVmStatus.of(request(kill, vm)); }
    TenantVmEnd waitClosed(Handle vm) { return TenantVmEnd.of(request(waitClosed, vm)); }

    private static int request(MethodHandle function, Handle target) {
        target.acquire();
        try {
            return (int) function.invokeExact(target.host(), target.raw);
        } catch (Throwable thrown) {
            throw unexpected(thrown);
        } finally {
            target.release();
        }
    }
}
