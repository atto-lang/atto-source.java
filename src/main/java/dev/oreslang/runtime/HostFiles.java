package dev.oreslang.runtime;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Whole files as texts, for std.fs. The rules and the errors are those of
 * native/src/host_fs_broker.c and AttoHostFileTextV1.hpp in atto-source.llvm, which the
 * native compilers and every TenantVM use: change them together.
 *
 * <p>The kernel keeps each path beneath the folder that the program was started in, in one
 * step: with openat2 on Linux and O_RESOLVE_BENEATH on macOS. There is no fallback without that.
 */
public final class HostFiles {
    static final int MAXIMUM_BYTES = 1_048_576;
    private static final int PATH_LIMIT = 1024;

    private final OresContext context;
    // Only the file thread uses these.
    private Folder root;
    private String rootPath;

    HostFiles(OresContext context) {
        this.context = context;
    }

    /** The whole file, which is at most 1 MiB of valid UTF-8. */
    public OresFuture<String> readText(String path) {
        boolean granted = granted(RuntimePermissions.Permission.READ);
        return submit("host_fs.read_text", () -> {
            String name = plainPath(path);
            authorize(name, granted, RuntimePermissions.Permission.READ);
            return root.read(name);
        });
    }

    /** Replaces the whole file, or changes nothing. Its folder has to exist. */
    public OresFuture<Void> writeText(String path, String text) {
        boolean granted = granted(RuntimePermissions.Permission.WRITE);
        return submit("host_fs.write_text", () -> {
            String name = plainPath(path);
            if (text.length() > MAXIMUM_BYTES) throw failure("resource_limit");
            byte[] bytes = utf8(text);
            if (bytes.length > MAXIMUM_BYTES) throw failure("resource_limit");
            authorize(name, granted, RuntimePermissions.Permission.WRITE);
            root.replace(name, bytes);
            return null;
        });
    }

    /** An actor can have fewer capabilities than its program, so this asks on the caller's thread. */
    private boolean granted(RuntimePermissions.Permission permission) {
        try {
            context.requireCapability(permission.capability(), "std.fs");
            return true;
        } catch (SecurityException refused) {
            return false;
        }
    }

    private <T> OresFuture<T> submit(String operation, Callable<T> work) {
        AtomicReference<OresFuture<T>> waiting = new AtomicReference<>();
        OresFuture<T> result = context.nativeIo().submitFile(operation, () -> {
            // Nobody waits any more, and a write must not happen later.
            OresFuture<T> future = waiting.get();
            if (future != null && future.abandoned()) throw failure("cancelled");
            return work.call();
        });
        waiting.set(result);
        return result;
    }

    private void authorize(String name, boolean granted, RuntimePermissions.Permission permission) throws IOException {
        if (!isPath(name)) throw failure("invalid_path");
        if (!granted) throw failure("permission_denied");
        if (rootPath == null) rootPath = Path.of("").toRealPath().toString();
        if (!context.runtimePermissions().allowsFileBeneath(permission, rootPath, name)) {
            throw failure("permission_denied");
        }
        if (root == null) {
            Folder opened = new Folder(rootPath);
            try {
                context.nativeIo().register(opened);
            } catch (Exception closed) {
                if (!context.nativeIo().ownsResource(opened)) opened.close();
                throw failure("io_error");
            }
            root = opened;
        }
    }

    private static String plainPath(String path) {
        String name = path.startsWith("./") ? path.substring(2) : path;
        if (name.length() >= PATH_LIMIT || utf8(name).length >= PATH_LIMIT) throw failure("invalid_path");
        return name;
    }

    static boolean isPath(String text) {
        if (text.isEmpty() || text.charAt(0) == '/' || text.charAt(0) == '-') return false;
        for (int at = 0; at < text.length(); at++) {
            char letter = text.charAt(at);
            if (letter < 32 || letter == 127 || letter == '\\' || letter == ':') return false;
        }
        for (String part : text.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        }
        return true;
    }

    private static byte[] utf8(String text) {
        try {
            ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(text));
            return Arrays.copyOfRange(bytes.array(), bytes.arrayOffset(), bytes.arrayOffset() + bytes.limit());
        } catch (CharacterCodingException invalid) {
            // A string of a program is always valid. One that is not has no bytes to write.
            throw failure("invalid_utf8");
        }
    }

    /** The message is the name of an FsErrorKind of std.fs. */
    private static RuntimeException failure(String kind) {
        return GuestOrdinaryThrow.signal(GuestErrorValue.baseError(kind));
    }

    /** The system calls, and what differs between the systems. */
    private static final class Posix {
        static final boolean MAC = System.getProperty("os.name", "").startsWith("Mac");
        static final boolean ARM = System.getProperty("os.arch", "").equals("aarch64");
        static final boolean SUPPORTED = (MAC || System.getProperty("os.name", "").equals("Linux"))
                && (ARM || System.getProperty("os.arch", "").matches("amd64|x86_64"));

        static final int NOT_PERMITTED = 1, NO_ENTRY = 2, INTERRUPTED = 4, INPUT_OUTPUT = 5, NO_MEMORY = 12,
                NO_ACCESS = 13, EXISTS = 17, CROSS_DEVICE = 18, NOT_DIRECTORY = 20, IS_DIRECTORY = 21, INVALID = 22,
                TOO_BIG = 27, NO_SPACE = 28, READ_ONLY = 30;
        static final int LOOP = MAC ? 62 : 40, NAME_TOO_LONG = MAC ? 63 : 36, QUOTA = MAC ? 69 : 122;
        static final int NOT_CAPABLE = 107; // macOS

        static final int WRITE_ONLY = 1;
        static final int DIRECTORY = MAC ? 0x100000 : ARM ? 0x4000 : 0x10000;
        static final int NO_FOLLOW = MAC ? 0x100 : ARM ? 0x8000 : 0x20000;
        static final int NON_BLOCKING = MAC ? 0x4 : 0x800;
        static final int CLOSE_ON_EXEC = MAC ? 0x1000000 : 0x80000;
        static final int CREATE = MAC ? 0x200 : 0x40;
        static final int EXCLUSIVE = MAC ? 0x800 : 0x80;
        static final int BENEATH = 0x1000, NO_FOLLOW_ANY = 0x20000000; // macOS
        static final int CURRENT_FOLDER = MAC ? -2 : -100;

        private static final Linker LINKER = Linker.nativeLinker();
        private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;
        private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;
        private static final java.lang.foreign.AddressLayout ADDRESS = ValueLayout.ADDRESS;
        private static final MemoryLayout STATE = Linker.Option.captureStateLayout();
        private static final long ERRNO = STATE.byteOffset(MemoryLayout.PathElement.groupElement("errno"));
        // Intel Macs keep the record of an older system under the plain names.
        private static final String RECORD = MAC && !ARM ? "$INODE64" : "";

        private static final MethodHandle OPENAT = call("openat", 3, INT, INT, ADDRESS, INT, INT);
        private static final MethodHandle SYSCALL = call("syscall", 1, LONG, LONG, LONG, ADDRESS, ADDRESS, LONG);
        private static final MethodHandle FSTAT = call("fstat" + RECORD, -1, INT, INT, ADDRESS);
        private static final MethodHandle FSTATAT = call("fstatat" + RECORD, -1, INT, INT, ADDRESS, ADDRESS, INT);
        private static final MethodHandle READ = call("read", -1, LONG, INT, ADDRESS, LONG);
        private static final MethodHandle WRITE = call("write", -1, LONG, INT, ADDRESS, LONG);
        private static final MethodHandle FSYNC = call("fsync", -1, INT, INT);
        private static final MethodHandle CLOSE = call("close", -1, INT, INT);
        private static final MethodHandle RENAMEAT = call("renameat", -1, INT, INT, ADDRESS, INT, ADDRESS);
        private static final MethodHandle UNLINKAT = call("unlinkat", -1, INT, INT, ADDRESS, INT);

        private static MethodHandle call(String name, int firstVariable, MemoryLayout result, MemoryLayout... arguments) {
            var errno = Linker.Option.captureCallState("errno");
            var type = FunctionDescriptor.of(result, arguments);
            var symbol = LINKER.defaultLookup().find(name).orElseThrow();
            return firstVariable < 0 ? LINKER.downcallHandle(symbol, type, errno)
                    : LINKER.downcallHandle(symbol, type, errno, Linker.Option.firstVariadicArg(firstVariable));
        }

        static MemorySegment state(Arena arena) { return arena.allocate(STATE); }
        static int error(MemorySegment state) { return state.get(INT, ERRNO); }

        static int openAt(MemorySegment state, int folder, MemorySegment name, int flags, int mode) {
            try { return (int) OPENAT.invokeExact(state, folder, name, flags, mode); } catch (Throwable error) { throw never(error); }
        }

        static int openAt2(MemorySegment state, int folder, MemorySegment name, MemorySegment how) {
            try { return (int) (long) SYSCALL.invokeExact(state, 437L, (long) folder, name, how, how.byteSize()); } catch (Throwable error) { throw never(error); }
        }

        static int fstat(MemorySegment state, int file, MemorySegment facts) {
            try { return (int) FSTAT.invokeExact(state, file, facts); } catch (Throwable error) { throw never(error); }
        }

        static int fstatAt(MemorySegment state, int folder, MemorySegment name, MemorySegment facts) {
            try { return (int) FSTATAT.invokeExact(state, folder, name, facts, MAC ? 0x20 : 0x100); } catch (Throwable error) { throw never(error); }
        }

        static long read(MemorySegment state, int file, MemorySegment into) {
            try { return (long) READ.invokeExact(state, file, into, into.byteSize()); } catch (Throwable error) { throw never(error); }
        }

        static long write(MemorySegment state, int file, MemorySegment from) {
            try { return (long) WRITE.invokeExact(state, file, from, from.byteSize()); } catch (Throwable error) { throw never(error); }
        }

        static int fsync(MemorySegment state, int file) {
            try { return (int) FSYNC.invokeExact(state, file); } catch (Throwable error) { throw never(error); }
        }

        static int close(MemorySegment state, int file) {
            try { return (int) CLOSE.invokeExact(state, file); } catch (Throwable error) { throw never(error); }
        }

        static int renameAt(MemorySegment state, int folder, MemorySegment from, MemorySegment to) {
            try { return (int) RENAMEAT.invokeExact(state, folder, from, folder, to); } catch (Throwable error) { throw never(error); }
        }

        static int unlinkAt(MemorySegment state, int folder, MemorySegment name) {
            try { return (int) UNLINKAT.invokeExact(state, folder, name, 0); } catch (Throwable error) { throw never(error); }
        }

        private static RuntimeException never(Throwable error) {
            if (error instanceof Error fatal) throw fatal;
            return error instanceof RuntimeException failure ? failure : new IllegalStateException(error);
        }

        static RuntimeException failed(int error) {
            return failure(error == NO_ENTRY || error == NOT_DIRECTORY ? "not_found"
                    : error == INVALID || error == NAME_TOO_LONG ? "invalid_path"
                    : error == IS_DIRECTORY ? "not_file"
                    : error == NO_ACCESS || error == NOT_PERMITTED || error == CROSS_DEVICE || error == READ_ONLY
                            || error == LOOP ? "permission_denied"
                    : error == TOO_BIG || error == NO_SPACE || error == NO_MEMORY || error == QUOTA ? "resource_limit"
                    : "io_error");
        }
    }

    private record Facts(int mode, long links, long device, long size) {
        boolean isRegular() { return (mode & 0xF000) == 0x8000; }
        boolean isDirectory() { return (mode & 0xF000) == 0x4000; }

        /** The layouts of struct stat. */
        static Facts of(MemorySegment data) {
            if (Posix.MAC) {
                return new Facts(Short.toUnsignedInt(data.get(ValueLayout.JAVA_SHORT, 4)),
                        Short.toUnsignedInt(data.get(ValueLayout.JAVA_SHORT, 6)),
                        data.get(Posix.INT, 0), data.get(Posix.LONG, 96));
            }
            if (Posix.ARM) {
                return new Facts(data.get(Posix.INT, 16), Integer.toUnsignedLong(data.get(Posix.INT, 20)),
                        data.get(Posix.LONG, 0), data.get(Posix.LONG, 48));
            }
            return new Facts(data.get(Posix.INT, 24), data.get(Posix.LONG, 16),
                    data.get(Posix.LONG, 0), data.get(Posix.LONG, 48));
        }

        static Facts read(Arena arena, MemorySegment state, int file) {
            MemorySegment data = arena.allocate(256, 8);
            if (Posix.fstat(state, file, data) != 0) throw Posix.failed(Posix.error(state));
            return of(data);
        }
    }

    /** The folder that the program was started in. */
    private static final class Folder implements AutoCloseable {
        private final int descriptor;
        private final long device;

        Folder(String path) {
            if (!Posix.SUPPORTED) throw failure("unsupported");
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment state = Posix.state(arena);
                descriptor = Posix.openAt(state, Posix.CURRENT_FOLDER, arena.allocateFrom(path),
                        Posix.DIRECTORY | Posix.NO_FOLLOW | Posix.CLOSE_ON_EXEC, 0);
                if (descriptor < 0) throw Posix.failed(Posix.error(state));
                boolean usable = false;
                try {
                    device = Facts.read(arena, state, descriptor).device();
                    if (!confines(arena, state)) throw failure("unsupported");
                    usable = true;
                } finally {
                    if (!usable) Posix.close(state, descriptor);
                }
            }
        }

        // A kernel that does not know a flag of open ignores it, so ask for what it must
        // refuse. An old Linux has no openat2 at all, which fails each operation.
        private boolean confines(Arena arena, MemorySegment state) {
            if (!Posix.MAC) return true;
            int opened = Posix.openAt(state, descriptor, arena.allocateFrom(".."),
                    Posix.DIRECTORY | Posix.CLOSE_ON_EXEC | Posix.BENEATH, 0);
            if (opened < 0) return Posix.error(state) == Posix.NOT_CAPABLE;
            Posix.close(state, opened);
            return false;
        }

        @Override public void close() {
            try (Arena arena = Arena.ofConfined()) {
                Posix.close(Posix.state(arena), descriptor);
            }
        }

        private int openBeneath(Arena arena, MemorySegment state, String path, int flags, int linuxFlags) {
            int opened;
            if (Posix.MAC) {
                opened = Posix.openAt(state, descriptor, arena.allocateFrom(path),
                        flags | Posix.CLOSE_ON_EXEC | Posix.BENEATH | Posix.NO_FOLLOW_ANY, 0);
            } else {
                // RESOLVE_NO_XDEV, NO_MAGICLINKS, NO_SYMLINKS and BENEATH. NO_SYMLINKS refuses a link by
                // itself: with O_NOFOLLOW a link to a folder would be "not a directory", as if nothing were there.
                opened = Posix.openAt2(state, descriptor, arena.allocateFrom(path), arena.allocateFrom(
                        ValueLayout.JAVA_LONG, flags | linuxFlags | Posix.CLOSE_ON_EXEC, 0, 1 | 2 | 4 | 8));
            }
            if (opened < 0) {
                int error = Posix.error(state);
                throw Posix.failed(Posix.MAC && error == Posix.NOT_CAPABLE ? Posix.CROSS_DEVICE : error);
            }
            boolean usable = !Posix.MAC;
            try {
                usable = usable || Facts.read(arena, state, opened).device() == device;
            } finally {
                if (!usable) Posix.close(state, opened);
            }
            if (!usable) throw Posix.failed(Posix.CROSS_DEVICE);
            return opened;
        }

        String read(String path) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment state = Posix.state(arena);
                // A pipe without a writer must not hold up the open; it is refused below.
                int file = openBeneath(arena, state, path, Posix.NON_BLOCKING, Posix.NO_FOLLOW);
                byte[] bytes;
                try {
                    Facts facts = Facts.read(arena, state, file);
                    requirePlainFile(facts);
                    if (facts.size() > MAXIMUM_BYTES) throw Posix.failed(Posix.TOO_BIG);
                    bytes = readAll(arena, state, file, (int) facts.size());
                } finally {
                    Posix.close(state, file);
                }
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException invalid) {
                throw failure("invalid_utf8");
            }
        }

        private static byte[] readAll(Arena arena, MemorySegment state, int file, int size) {
            // One byte more than the size shows that the file did not grow.
            MemorySegment bytes = arena.allocate(size + 1);
            int length = 0;
            while (true) {
                if (length == bytes.byteSize()) {
                    if (length > MAXIMUM_BYTES) throw Posix.failed(Posix.TOO_BIG);
                    bytes = arena.allocate(Math.min(MAXIMUM_BYTES + 1, length * 2)).copyFrom(bytes);
                }
                long count = Posix.read(state, file, bytes.asSlice(length));
                if (count == 0) break;
                if (count > 0) length += (int) count;
                else if (Posix.error(state) != Posix.INTERRUPTED) throw Posix.failed(Posix.error(state));
            }
            if (length > MAXIMUM_BYTES) throw Posix.failed(Posix.TOO_BIG);
            return bytes.asSlice(0, length).toArray(ValueLayout.JAVA_BYTE);
        }

        void replace(String path, byte[] text) {
            int slash = path.lastIndexOf('/');
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment state = Posix.state(arena);
                int folder = slash < 0 ? descriptor
                        : openBeneath(arena, state, path.substring(0, slash), Posix.DIRECTORY, 0);
                try {
                    Ending.write(() -> replace(arena, state, folder, path.substring(slash + 1), text));
                } finally {
                    if (slash >= 0) Posix.close(state, folder);
                }
            }
        }

        // The new text goes to a file next to the old one, which then takes its name. So
        // others see the old text or the new one, and another name of the old file keeps its text.
        private static void replace(Arena arena, MemorySegment state, int folder, String leaf, byte[] text) {
            MemorySegment name = arena.allocateFrom(leaf);
            MemorySegment facts = arena.allocate(256, 8);
            if (Posix.fstatAt(state, folder, name, facts) == 0) requirePlainFile(Facts.of(facts));
            else if (Posix.error(state) != Posix.NO_ENTRY) throw Posix.failed(Posix.error(state));

            MemorySegment made = MemorySegment.NULL;
            int file = -1;
            int reason = 0;
            for (int attempt = 0; attempt < 4 && file < 0; attempt++) {
                byte[] random = new byte[16];
                Ending.RANDOM.nextBytes(random);
                made = arena.allocateFrom(".atto-t-" + HexFormat.of().formatHex(random));
                file = Posix.openAt(state, folder, made, Posix.WRITE_ONLY | Posix.CREATE | Posix.EXCLUSIVE
                        | Posix.CLOSE_ON_EXEC | Posix.NO_FOLLOW, 0600);
                if (file < 0 && (reason = Posix.error(state)) != Posix.EXISTS) break;
            }
            if (file < 0) throw Posix.failed(reason);
            reason = writeAll(state, file, arena.allocateFrom(ValueLayout.JAVA_BYTE, text));
            if (reason == 0 && Posix.fsync(state, file) != 0) reason = Posix.error(state);
            if (Posix.close(state, file) != 0 && reason == 0) reason = Posix.error(state);
            if (reason == 0 && Posix.renameAt(state, folder, made, name) != 0) reason = Posix.error(state);
            if (reason == 0) return;
            Posix.unlinkAt(state, folder, made);
            throw Posix.failed(reason);
        }

        private static int writeAll(MemorySegment state, int file, MemorySegment text) {
            for (long done = 0; done < text.byteSize();) {
                long count = Posix.write(state, file, text.asSlice(done));
                if (count > 0) done += count;
                else if (count == 0) return Posix.INPUT_OUTPUT;
                else if (Posix.error(state) != Posix.INTERRUPTED) return Posix.error(state);
            }
            return 0;
        }

        private static void requirePlainFile(Facts facts) {
            if (!facts.isRegular() || facts.links() != 1 || facts.size() < 0) {
                throw Posix.failed(facts.isDirectory() ? Posix.IS_DIRECTORY : Posix.NO_ACCESS);
            }
        }
    }

    /** A process that is told to stop finishes the write that has begun, and begins no other. */
    private static final class Ending {
        static final SecureRandom RANDOM = new SecureRandom();
        private static final ReentrantLock WRITING = new ReentrantLock();

        static {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { WRITING.tryLock(10, TimeUnit.SECONDS); } // and never unlocks
                catch (InterruptedException ended) { Thread.currentThread().interrupt(); }
            }, "atto-files-end"));
        }

        static void write(Runnable work) {
            WRITING.lock();
            try { work.run(); } finally { WRITING.unlock(); }
        }
    }
}
