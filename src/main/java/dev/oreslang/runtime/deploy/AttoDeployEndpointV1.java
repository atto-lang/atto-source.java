package dev.oreslang.runtime.deploy;

import jdk.net.ExtendedSocketOptions;

import java.io.IOException;
import java.net.ConnectException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * The control endpoint for {@code atto-deploy} (one process, one host): a Unix
 * socket that speaks atto-deploy-control/1, as atto-source.llvm documents it in
 * docs/ATTO_DEPLOY_CONTROL_V1.md. It adds no deployment rules.
 *
 * <p>It has no thread. The host calls {@link #poll} again and again from one
 * control thread that runs no actors. Connections are served one after the
 * other; one that stalls is closed after {@link #IO_MILLISECONDS}. With
 * {@link #keepPromoted} a virtual thread writes to the disk, so that a poll does
 * not wait for it.</p>
 *
 * <p><b>Authority.</b> The directory of the socket must be private to this user,
 * and the connecting process must run as the same user. Whoever can run programs
 * as that user can deploy, unless {@link #trust} limits the images. Not a remote
 * or multi-tenant API.</p>
 */
public final class AttoDeployEndpointV1 implements AutoCloseable {
    public static final int MAXIMUM_TARGETS = 64, MAXIMUM_REQUEST = 4096, IO_MILLISECONDS = 2000, TICK_MILLISECONDS = 50;
    private static final String PROTOCOL = "atto-deploy-control/1";
    private static final int MAXIMUM_FIELDS = 9, RECEIPT_CAPACITY = 32;
    private static final String[] STATUS = {"OK", "INVALID_ARTIFACT", "INCOMPATIBLE", "STALE_EPOCH", "BUSY", "NO_CANDIDATE",
            "BAD_MEMBER", "INVALID_ARGUMENT", "RESOURCE_LIMIT", "ROLLBACK_UNAVAILABLE", "NO_ELIGIBLE_ROUTE",
            "OPERATION_CONFLICT", "RECEIPT_EXPIRED", "OUTCOME_UNKNOWN"};
    private static final int MAXIMUM_STARTS = 3;
    private static final CompletableFuture<Void> DONE = CompletableFuture.completedFuture(null);

    private record Receipt(long sequence, String request, String kind, AttoDeployTargetV1.Outcome outcome, AttoDeployTargetV1.State after) { }

    /** @param signature empty if nobody had to sign it */
    private record Version(String sha256, String signature) { }

    private static final class Entry {
        final String name, type;
        final AttoDeployTargetV1 target;
        final Map<Object, Version> images = new IdentityHashMap<>();
        /** Another process or an earlier run never has this number. */
        final long namespace = new SecureRandom().nextLong() | 1;
        long issued, high;
        final Receipt[] receipts = new Receipt[RECEIPT_CAPACITY];

        // With a store:
        /** What its record names, or null. */
        String saved;
        /** Starts with that version which were not good ones, unsigned. */
        long starts;
        /** The record cannot be read. */
        boolean damaged;
        /** The image that the record is about, and one that it should be about. */
        Object recorded, unsaved;
        /** SHA-256 of images with a record that they are being tried. */
        final Set<String> tried = new HashSet<>();
        /** This start is a good one, which those records do not say yet. */
        boolean confirmTried;
        /** What promoted the stable version, or the recorded one, and what will have promoted the candidate. Each may be null. */
        AttoDeployStoreV1.Promotion by, promoting;
        /** When this start counts as a good one, or 0. */
        long confirmAt;
        String fault;

        Entry(String name, String type, AttoDeployTargetV1 target) {
            this.name = name;
            this.type = type;
            this.target = target;
        }
        String operation(long sequence) { return Long.toUnsignedString(namespace) + ":" + sequence; }
    }

    private static final class Client {
        final SocketChannel channel;
        final ByteBuffer request = ByteBuffer.allocate(MAXIMUM_REQUEST);
        long deadline;
        CompletableFuture<String> answer;
        ByteBuffer reply;

        Client(SocketChannel channel, long deadline) {
            this.channel = channel;
            this.deadline = deadline;
        }
    }

    private final Path path;
    /** Ends with the process, or null. */
    private final FileChannel lockFile;
    private final ServerSocketChannel listener;
    private final Selector selector;
    private final SelectionKey accepting;
    private final String user;
    private final List<Entry> entries = new CopyOnWriteArrayList<>();
    private final Queue<Runnable> steps = new ConcurrentLinkedQueue<>();
    private Client client;
    private boolean ticks;
    private long nextTick;

    /** Null: images need no signature. */
    private AttoDeployTrustV1 trust;
    private AttoDeployStoreV1 store;
    private String build;
    private int confirmMilliseconds;
    private Consumer<String> report;
    /** The last writing, which ends on the polling thread. */
    private CompletableFuture<Void> storing = DONE;
    private boolean storeChanged, sweep;
    /** SHA-256 of an image that is in the store and not loaded yet, or null. */
    private String staging;

    private AttoDeployEndpointV1(Path path, FileChannel lockFile, ServerSocketChannel listener, Selector selector, String user)
            throws IOException {
        this.path = path;
        this.lockFile = lockFile;
        this.listener = listener;
        this.selector = selector;
        this.user = user;
        this.accepting = listener.register(selector, SelectionKey.OP_ACCEPT);
    }

    /**
     * Create the socket, and replace one that a dead process left.
     *
     * @param path an unused absolute path in a directory that only this user can enter
     * @throws IOException if the path cannot be used
     */
    public static AttoDeployEndpointV1 open(Path path) throws IOException {
        Path directory = path.getParent();
        if (!path.isAbsolute() || directory == null) throw unusable(path, "not an absolute path");
        if (!Files.isDirectory(directory)) throw unusable(path, "no such directory");
        if (shared(Files.getPosixFilePermissions(directory)))
            throw unusable(path, "others can enter " + directory);
        // A live socket whose queue is full refuses connections like a dead one. The lock tells them apart.
        Path lockPath = directory.resolve(path.getFileName() + ".lock");
        FileChannel lockFile = FileChannel.open(lockPath, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            FileLock lock;
            try { lock = lockFile.tryLock(); } catch (OverlappingFileLockException sameProcess) { lock = null; }
            if (lock == null) throw unusable(path, "in use by another process");
            String user = Files.getOwner(lockPath).getName();
            if (!Files.getOwner(directory).getName().equals(user)) throw unusable(path, directory + " belongs to another user");
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!dead(path)) throw unusable(path, "it exists");
                Files.delete(path);
            }
            return listen(path, path, lockFile, user);
        } catch (IOException | RuntimeException failure) {
            lockFile.close();
            throw failure;
        }
    }

    /**
     * Create a socket that {@code atto-deploy --service NAME} finds next to those
     * of the other processes of the service: {@code DIR/NAME/PID.sock}. DIR is
     * {@code $ATTO_DEPLOY_DIR}, or {@code /tmp/atto-deploy-UID}.
     *
     * @param service 1 to 48 of a to z, 0 to 9, dots, dashes and underscores, and a letter or digit first
     * @throws IOException if the name or the directory cannot be used
     */
    public static AttoDeployEndpointV1 openService(String service) throws IOException {
        String chosen = System.getenv("ATTO_DEPLOY_DIR");
        return openService(service, chosen == null || chosen.isEmpty() ? null : Path.of(chosen));
    }

    /** @param chosen DIR, or null for the one in /tmp */
    public static AttoDeployEndpointV1 openService(String service, Path chosen) throws IOException {
        if (!service.matches("[a-z0-9][a-z0-9._-]{0,47}")) throw new IOException(
                "a service name has 1 to 48 of a to z, 0 to 9, '.', '_' and '-', and starts with a letter or digit: " + oneLine(service));
        Path mine = Files.createTempFile("atto-deploy", null);
        UserPrincipal owner;
        Object uid;
        try {
            owner = Files.getOwner(mine);
            uid = Files.getAttribute(mine, "unix:uid");
        } finally {
            Files.delete(mine);
        }
        Path parent = chosen != null ? chosen : Path.of("/tmp/atto-deploy-" + uid), directory = parent.resolve(service);
        if (!parent.isAbsolute()) throw unusable(parent, "not an absolute path");
        // Only a path that the user chose may lead through a symbolic link.
        makePrivate(parent, owner, chosen != null);
        makePrivate(directory, owner, false);
        // Native programs take turns with flock, which Java does not have. So this only removes the
        // sockets of processes that are gone, and its own appears under its name once it listens.
        try (DirectoryStream<Path> sockets = Files.newDirectoryStream(directory, "*.sock")) {
            for (Path socket : sockets) {
                try {
                    if (ended(socket.getFileName().toString()) && dead(socket)) Files.deleteIfExists(socket);
                } catch (NoSuchFileException gone) {
                    // Another process was faster.
                }
            }
        }
        long pid = ProcessHandle.current().pid();
        Path starting = directory.resolve(pid + "-" + Long.toUnsignedString(new SecureRandom().nextLong(), 36) + ".new");
        for (int at = 0; at < 100; at++) { // containers that share the directory can have equal process IDs
            Path path = directory.resolve(pid + (at == 0 ? "" : "-" + at) + ".sock");
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return listen(starting, path, null, owner.getName());
        }
        throw unusable(directory, "too many sockets of process " + pid);
    }

    private static void makePrivate(Path directory, UserPrincipal owner, boolean follow) throws IOException {
        LinkOption[] links = follow ? new LinkOption[0] : new LinkOption[]{LinkOption.NOFOLLOW_LINKS};
        if (!Files.exists(directory, links)) {
            try {
                Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (FileAlreadyExistsException otherProcess) {
                // Checked like any other.
            }
        }
        PosixFileAttributes found = Files.readAttributes(directory, PosixFileAttributes.class, links);
        if (!found.isDirectory()) throw unusable(directory, "not a directory");
        if (!found.owner().equals(owner)) throw unusable(directory, "it belongs to another user");
        if (shared(found.permissions())) throw unusable(directory, "others can enter it");
    }

    static boolean shared(Set<PosixFilePermission> permissions) {
        return permissions.stream().anyMatch(access -> !access.name().startsWith("OWNER_"));
    }

    /** Whether the process that this socket is named after is gone. */
    private static boolean ended(String name) {
        int digits = 0;
        while (digits < name.length() && name.charAt(digits) >= '0' && name.charAt(digits) <= '9') digits++;
        return digits > 0 && digits < 19 && ProcessHandle.of(Long.parseLong(name.substring(0, digits))).isEmpty();
    }

    /** Listen under one name, and then take the other. */
    private static AttoDeployEndpointV1 listen(Path starting, Path path, FileChannel lockFile, String user) throws IOException {
        ServerSocketChannel listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        Selector selector = null;
        boolean bound = false;
        try {
            listener.bind(UnixDomainSocketAddress.of(starting), 8);
            bound = true;
            listener.configureBlocking(false);
            selector = Selector.open();
            AttoDeployEndpointV1 endpoint = new AttoDeployEndpointV1(path, lockFile, listener, selector, user);
            if (!starting.equals(path)) Files.move(starting, path);
            return endpoint;
        } catch (IOException | RuntimeException failure) {
            if (selector != null) selector.close();
            listener.close();
            if (bound) Files.deleteIfExists(starting);
            throw failure;
        }
    }

    private static IOException unusable(Path path, String why) {
        return new IOException("the actor control socket needs an unused absolute path in a directory that only this user can enter: "
                + path + ": " + why);
    }

    private static boolean dead(Path path) throws IOException {
        if (!Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther()) return false;
        try (SocketChannel probe = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            probe.configureBlocking(false);
            probe.connect(UnixDomainSocketAddress.of(path));
            return false;
        } catch (ConnectException refused) {
            return true;
        }
    }

    /**
     * From now on {@code stage} needs a signature by one of the keys in this file, and
     * so does a stored version at the next start: see "Signed images" in
     * atto-common-source contracts/v1/hot-deploy/README.md. Call it once, before
     * {@link #keepPromoted} and the first {@link #add}.
     *
     * @param file 1 to 16 lines {@code p256 KEY NAME}. Only its owner may be able to write it
     * @throws IOException if the file cannot be used. The program must not go on without the check
     */
    public void trust(Path file) throws IOException {
        if (trust != null || store != null || !entries.isEmpty()) throw new IllegalStateException("the trusted deploy keys must be given once, and before the store and the first target");
        trust = AttoDeployTrustV1.read(file);
    }

    /** Whether this process may run the image: every image while no keys are trusted. */
    private boolean allowed(Entry entry, String sha256, String signature) { return trust == null || trust.signed(entry.name, sha256, signature); }

    /**
     * Keep promoted versions in a directory. Call it before the first {@link #add}
     * and {@link #poll}. From then on a target that is an {@link AttoRestartDeployTargetV1}
     * starts on the version that an earlier process of the same build promoted. If that
     * version cannot be used, this is reported, and the target starts as it was built.
     *
     * <p>A version that was promoted, but not started well in three attempts, is not
     * started again.</p>
     *
     * @param directory           an absolute path that only this user can enter. One process uses it at a time
     * @param build               identifies the program without what was deployed to it: up to 127 letters, digits, dots, dashes
     *                            and underscores. What was promoted on another build is forgotten
     * @param confirmMilliseconds a start is a good one this long after {@link #add}, or when {@link #confirmStart} says so
     * @param report              takes one line for the host's log. Called by the thread that adds or polls
     * @throws IOException if the directory cannot be used
     */
    public void keepPromoted(Path directory, String build, int confirmMilliseconds, Consumer<String> report) throws IOException {
        Objects.requireNonNull(report, "report");
        if (!build.matches("[A-Za-z0-9._-]{1,127}")) throw new IllegalArgumentException("not a name for a build: " + oneLine(build));
        if (confirmMilliseconds < 1) throw new IllegalArgumentException("the time until a start is a good one must be positive");
        if (store != null || !entries.isEmpty()) throw new IllegalStateException("the store must be chosen once, and before the first target");
        AttoDeployStoreV1 opened = AttoDeployStoreV1.open(directory);
        try {
            opened.forgetOtherBuilds(build);
            opened.sweep(Set.of()); // images that a crash left
        } catch (IOException | RuntimeException failure) {
            opened.close();
            throw failure;
        }
        this.build = build;
        this.confirmMilliseconds = confirmMilliseconds;
        this.report = report;
        store = opened;
    }

    /**
     * Offer a target under a name. Any thread may call this. With {@link #keepPromoted}
     * call it before the target has members. It then waits for the disk and for
     * {@link AttoDeployTargetV1#load}, which must not need the calling thread to finish.
     *
     * @param name 1 to 63 letters, digits, dots, dashes or underscores
     * @return false if the name is taken or cannot be used, or there are too many
     */
    public synchronized boolean add(String name, String actorType, AttoDeployTargetV1 target) {
        Objects.requireNonNull(target, "target");
        if (!name.matches("[A-Za-z0-9._-]{1,63}") || !actorType.matches("[A-Za-z0-9._]{1,127}")
                || entries.size() == MAXIMUM_TARGETS || entry(name) != null) return false;
        Entry entry = new Entry(name, actorType, target);
        if (store != null && target instanceof AttoRestartDeployTargetV1 restarts) {
            begin(entry, restarts);
            if (restarts.stateOutlivesProcess()) takeBack(entry, restarts);
        }
        entries.add(entry);
        if (store != null) onPoll(() -> { // unload an image that did not fit
            ticks = true;
            nextTick = now();
        });
        return true;
    }

    /** Start on the stored version. The entry is not visible to the polling thread yet. */
    private void begin(Entry entry, AttoRestartDeployTargetV1 target) {
        try {
            AttoDeployStoreV1.Promoted record = store.read(entry.name);
            if (record == null) return;
            if (!allowed(entry, record.sha256(), record.signature())) {
                report.accept("actor " + entry.name + " starts on the program's own version: no trusted key signed the stored one");
                return;
            }
            entry.saved = record.sha256();
            entry.starts = record.starts();
            entry.by = record.by();
            if (!starts(entry)) throw new IOException("none of its last " + MAXIMUM_STARTS + " starts with the stored version was a good one");
            if (!record.type().equals(entry.type)) throw new IOException("the stored version is one of " + record.type());
            // Counted before any code of the image runs.
            entry.starts++;
            store.write(entry.name, new AttoDeployStoreV1.Promoted(record.build(), record.type(), entry.saved, entry.starts, record.signature(), record.by()));
            Object image;
            try {
                image = target.load(store.image(entry.saved), entry.saved).join();
            } catch (CompletionException failure) {
                throw new IOException(String.valueOf(cause(failure).getMessage()), failure);
            }
            entry.images.put(image, new Version(entry.saved, record.signature()));
            AttoDeployTargetV1.Outcome begun = target.begin(image);
            if (begun.status() != AttoDeployRouteV1.OK)
                throw new IOException("the stored version does not fit this program: " + (begun.reason() != null ? begun.reason() : STATUS[begun.status()]));
            entry.recorded = image;
            entry.confirmAt = now() + confirmMilliseconds;
        } catch (IOException | RuntimeException failure) {
            entry.damaged = entry.saved == null;
            report.accept("actor " + entry.name + " starts on the program's own version: " + oneLine(String.valueOf(failure.getMessage())));
        }
    }

    /** Versions that were being tried when a process ended. The stable one goes on with what they saved. */
    private void takeBack(Entry entry, AttoRestartDeployTargetV1 target) {
        List<String> tried;
        try {
            tried = store.tried(entry.name);
        } catch (IOException failure) {
            report.accept("the versions of " + entry.name + " that were being tried cannot be read: " + oneLine(String.valueOf(failure.getMessage())));
            return;
        }
        for (String sha256 : tried) {
            try {
                takeBack(entry, target, sha256);
            } catch (IOException | RuntimeException failure) {
                // The record stays, so staging the same version again still helps.
                report.accept("what actor " + entry.name + " saved on version " + sha256 + ", which was being tried, cannot be taken back: "
                        + oneLine(String.valueOf(failure.getMessage())));
            }
        }
    }

    private void takeBack(Entry entry, AttoRestartDeployTargetV1 target, String sha256) throws IOException {
        String name = AttoDeployStoreV1.triedName(entry.name, sha256);
        // A process may have ended between the record of its promotion and the end of this one.
        if (sha256.equals(entry.saved)) {
            store.forget(name);
            return;
        }
        AttoDeployStoreV1.Promoted record = store.read(name);
        if (record == null) return;
        if (!record.sha256().equals(sha256)) throw new IOException("its record names another image");
        if (!allowed(entry, sha256, record.signature())) throw new IOException("no trusted key signed it");
        if (Long.compareUnsigned(record.starts(), MAXIMUM_STARTS) >= 0) throw new IOException("none of the last " + MAXIMUM_STARTS + " starts with it was a good one");
        if (!record.type().equals(entry.type)) throw new IOException("it is one of " + record.type());
        // Counted before any code of the image runs.
        store.write(name, new AttoDeployStoreV1.Promoted(record.build(), record.type(), sha256, record.starts() + 1, record.signature(), null));
        Object image;
        try {
            image = target.load(store.image(sha256), sha256).join();
        } catch (CompletionException failure) {
            throw new IOException(String.valueOf(cause(failure).getMessage()), failure);
        }
        entry.images.put(image, new Version(sha256, record.signature()));
        AttoDeployTargetV1.Outcome taken = target.takeBack(image);
        if (taken.status() != AttoDeployRouteV1.OK)
            throw new IOException("the version that runs now cannot go on from it: " + (taken.reason() != null ? taken.reason() : STATUS[taken.status()]));
        entry.tried.add(sha256);
        entry.confirmAt = now() + confirmMilliseconds;
    }

    private static boolean starts(Entry entry) { return Long.compareUnsigned(entry.starts, MAXIMUM_STARTS) < 0; }

    private static Throwable cause(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    /** The program runs well, so the next process may start on the same versions. Any thread may call this. */
    public void confirmStart() { onPoll(() -> entries.forEach(this::confirm)); }

    private void confirm(Entry entry) {
        if (entry.confirmAt == 0) return;
        entry.confirmAt = 0;
        entry.confirmTried = storeChanged = true;
        if (entry.unsaved != null) return; // another one was promoted, and starts without a count
        entry.unsaved = entry.recorded;
        storeChanged = true;
    }

    private Entry entry(String name) {
        for (Entry known : entries) if (known.name.equals(name)) return known;
        return null;
    }

    /**
     * Serve requests and go on with rollouts, for at most this long.
     *
     * @throws IOException if the socket itself fails; a client that fails is only dropped
     */
    public void poll(int milliseconds) throws IOException {
        long end = now() + Math.max(0, milliseconds);
        do {
            long wait = end - now();
            if (ticks) wait = Math.min(wait, nextTick - now());
            if (client != null && (client.answer == null || client.reply != null)) wait = Math.min(wait, client.deadline - now());
            for (Entry entry : entries) if (entry.confirmAt != 0) wait = Math.min(wait, entry.confirmAt - now());
            if (wait > 0) selector.select(wait); else selector.selectNow();
            selector.selectedKeys().clear();
            step();
            for (Entry entry : entries) if (entry.confirmAt != 0 && now() - entry.confirmAt >= 0) confirm(entry);
            if (client == null) accept();
            if (client != null) serve();
            if (ticks && now() - nextTick >= 0) tick();
            if (storeChanged) store();
        } while (now() - end < 0);
    }

    private void step() { for (Runnable step; (step = steps.poll()) != null; ) step.run(); }

    private static long now() { return System.nanoTime() / 1_000_000; }

    // ---- Connections ----

    private void accept() throws IOException {
        SocketChannel channel = listener.accept();
        if (channel == null) return;
        try {
            if (!channel.getOption(ExtendedSocketOptions.SO_PEERCRED).user().getName().equals(user)) {
                channel.close();
                return;
            }
            channel.configureBlocking(false);
            channel.register(selector, SelectionKey.OP_READ);
            client = new Client(channel, now() + IO_MILLISECONDS);
            accepting.interestOps(0); // one after the other
        } catch (IOException | RuntimeException gone) {
            channel.close();
        }
    }

    private void drop() throws IOException {
        client.channel.close();
        client = null;
        accepting.interestOps(SelectionKey.OP_ACCEPT);
    }

    private void serve() throws IOException {
        try {
            if (client.answer == null) {
                String request = read();
                if (request == null) return;
                client.channel.keyFor(selector).interestOps(0);
                // A canary may have promoted its version since. What could not be written is tried again.
                client.answer = store().thenCompose(stored -> answer(request.split("\t", -1)));
            }
            if (client.reply == null) {
                if (!client.answer.isDone()) return;
                client.reply = StandardCharsets.UTF_8.encode(client.answer.join() + "end\n"); // without this line it was cut short
                client.deadline = now() + IO_MILLISECONDS;
            }
            client.channel.write(client.reply);
            if (!client.reply.hasRemaining() || now() >= client.deadline) drop(); // the controller can look the receipt up
            else client.channel.keyFor(selector).interestOps(SelectionKey.OP_WRITE);
        } catch (IOException | RuntimeException failure) {
            drop(); // this client gets no complete answer; the next one is served
        }
    }

    /** One line, or null if it is not complete yet or the client was dropped. */
    private String read() throws IOException {
        int count = client.channel.read(client.request);
        byte[] line = client.request.array();
        int used = client.request.position(), end = 0;
        while (end < used && line[end] != '\n') end++;
        if (end == used) {
            if (count < 0 || !client.request.hasRemaining() || now() >= client.deadline) drop();
            return null;
        }
        // Exactly one request, and no NUL that would hide part of it.
        boolean whole = end == used - 1;
        for (int i = 0; i < end; i++) whole &= line[i] != 0;
        if (whole) {
            try {
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line, 0, end)).toString();
            } catch (CharacterCodingException notText) {
                // Dropped below.
            }
        }
        drop();
        return null;
    }

    // ---- Work between requests ----

    /** Go on with what takes time, and unload images that nothing runs. */
    private void tick() {
        boolean more = false;
        for (Entry entry : entries) {
            try {
                more |= entry.target.tick(now());
                if (entry.images.isEmpty()) continue;
                AttoDeployTargetV1.State state = entry.target.state();
                if (store != null && entry.target instanceof AttoRestartDeployTargetV1 && state.stable() != null
                        && state.stable() != (entry.unsaved != null ? entry.unsaved : entry.recorded)) {
                    entry.unsaved = state.stable();
                    entry.by = entry.promoting;
                    entry.promoting = null;
                    storeChanged = true;
                }
                for (Object image : List.copyOf(entry.images.keySet())) {
                    if (image == state.stable() || image == state.candidate()) continue;
                    if (!entry.target.retire(image)) {
                        more = true;
                        continue;
                    }
                    entry.images.remove(image);
                    storeChanged = sweep = true;
                }
            } catch (RuntimeException failure) {
                more = true; // the other cohorts go on, and this one is asked again
            }
        }
        ticks = more;
        nextTick = now() + TICK_MILLISECONDS;
    }

    // ---- The store ----

    private record Save(Entry entry, Object image, AttoDeployStoreV1.Promoted record) { }

    private static void offPoll(Runnable work) { Thread.ofVirtual().name("atto-deploy-store").start(work); }

    /**
     * Records what was promoted, and removes the copies that nobody needs. The
     * result is done, on the polling thread, when all that was known by now is
     * written or has failed.
     */
    private CompletableFuture<Void> store() {
        if (!storing.isDone()) return storing.thenCompose(stored -> store());
        storeChanged = false;
        if (store == null) return DONE;
        List<Save> saves = new ArrayList<>();
        List<Trial> trials = new ArrayList<>();
        Set<String> used = new HashSet<>();
        if (staging != null) used.add(staging);
        for (Entry entry : entries) {
            for (Version version : entry.images.values()) used.add(version.sha256());
            tried(entry, trials);
            if (entry.unsaved == null) continue;
            Version version = entry.images.get(entry.unsaved);
            saves.add(new Save(entry, entry.unsaved, new AttoDeployStoreV1.Promoted(build, entry.type, version.sha256(), 0, version.signature(), entry.by)));
        }
        if (saves.isEmpty() && trials.isEmpty() && !sweep) return DONE;
        sweep = false;
        return storing = CompletableFuture.supplyAsync(() -> {
            List<String> faults = new ArrayList<>();
            for (Save save : saves) {
                try {
                    store.write(save.entry().name, save.record());
                    // Its next process starts on it, and so needs no other record of it.
                    store.forget(AttoDeployStoreV1.triedName(save.entry().name, save.record().sha256()));
                    faults.add(null);
                } catch (IOException | RuntimeException failure) {
                    faults.add(oneLine(failure.toString()));
                }
            }
            try {
                for (Trial trial : trials) {
                    String name = AttoDeployStoreV1.triedName(trial.entry().name, trial.sha256());
                    if (trial.record() == null) store.forget(name); else store.write(name, trial.record());
                }
                store.sweep(used);
            } catch (IOException | RuntimeException failure) {
                // The next process counts one start more, and takes back a version that had left.
            }
            return faults;
        }, AttoDeployEndpointV1::offPoll).thenAcceptAsync(faults -> {
            for (Trial trial : trials) if (trial.record() == null) trial.entry().tried.remove(trial.sha256());
            for (int i = 0; i < saves.size(); i++) saved(saves.get(i), faults.get(i));
        }, this::onPoll);
    }

    /** @param record null if it has to go */
    private record Trial(Entry entry, String sha256, AttoDeployStoreV1.Promoted record) { }

    /** What to do with the records of the versions that are being tried. */
    private void tried(Entry entry, List<Trial> trials) {
        for (String sha256 : entry.tried) {
            Version version = entry.images.values().stream().filter(known -> known.sha256().equals(sha256)).findFirst().orElse(null);
            if (version == null && !sha256.equals(staging)) trials.add(new Trial(entry, sha256, null));
            else if (version != null && entry.confirmTried && version != entry.images.get(entry.unsaved)) trials.add(new Trial(entry, sha256, trial(entry, version)));
        }
        entry.confirmTried = false;
    }

    private AttoDeployStoreV1.Promoted trial(Entry entry, Version version) {
        return new AttoDeployStoreV1.Promoted(build, entry.type, version.sha256(), 0, version.signature(), null);
    }

    /** Before a version runs anything. The result is why that failed, or null, and is there on the polling thread. */
    private CompletableFuture<String> recordTrial(Entry entry, Version version) {
        if (!storing.isDone()) return storing.thenCompose(stored -> recordTrial(entry, version));
        entry.tried.add(version.sha256());
        CompletableFuture<String> written = CompletableFuture.supplyAsync(() -> {
            try {
                store.write(AttoDeployStoreV1.triedName(entry.name, version.sha256()), trial(entry, version));
                return null;
            } catch (IOException | RuntimeException failure) {
                return "the version could not be recorded: " + failure;
            }
        }, AttoDeployEndpointV1::offPoll).thenApplyAsync(fault -> fault, this::onPoll);
        storing = written.thenApply(fault -> null);
        return written;
    }

    private void saved(Save save, String fault) {
        Entry entry = save.entry();
        if (fault != null) {
            if (!fault.equals(entry.fault)) report.accept("the promoted version of " + entry.name + " could not be stored: " + fault);
            entry.fault = fault;
            return;
        }
        entry.saved = save.record().sha256();
        entry.recorded = save.image();
        entry.tried.remove(entry.saved);
        entry.starts = 0;
        entry.damaged = false;
        entry.fault = null;
        if (entry.unsaved == entry.recorded) entry.unsaved = null; // else another one was promoted meanwhile
    }

    /** What the next process would run. */
    private static String afterRestart(Entry entry) {
        return "after_restart\t" + (entry.damaged ? "unknown" : entry.saved != null && starts(entry) ? entry.saved : "host") + "\n"
                + (entry.starts == 0 ? "" : "unconfirmed_starts\t" + Long.toUnsignedString(entry.starts) + "\n");
    }

    // ---- Requests ----

    private static String head(int status) { return PROTOCOL + "\t" + status + "\t" + STATUS[status] + "\n"; }
    private static String nothing(int status, String error) {
        return head(status) + "ran\t0\n" + (error == null ? "" : "error\t" + oneLine(error) + "\n");
    }
    private static String oneLine(String text) { return text.replaceAll("\\p{Cntrl}", " "); }

    private CompletableFuture<String> answer(String[] fields) {
        if (fields.length > 1 && fields[0].equals(PROTOCOL) && fields[1].equals("stage")) return stage(fields);
        String reply = answerNow(fields);
        if (!reply.contains("\nkind\tpromote\n") || reply.contains(BEFORE_RESTART)) return CompletableFuture.completedFuture(reply);
        // The answer says what a restart would run.
        Entry entry = entry(fields[2]);
        return store().thenApply(stored -> reply + "stable\t" + image(entry, entry.target.state().stable(), "host") + "\n" + afterRestart(entry));
    }

    private static final String MALFORMED = nothing(AttoDeployRouteV1.INVALID_ARGUMENT, "malformed request");

    private String answerNow(String[] fields) {
        if (fields.length < 2 || fields.length > MAXIMUM_FIELDS || !fields[0].equals(PROTOCOL)) return MALFORMED;
        String verb = fields[1];
        if (verb.equals("inspect") && fields.length == 2) {
            tick();
            return inspect();
        }
        if (fields.length < 3) return MALFORMED;
        Entry entry = entry(fields[2]);
        if (entry == null) return nothing(AttoDeployRouteV1.INVALID_ARGUMENT, "unknown cohort");
        if (verb.equals("issue") && fields.length == 3) {
            long next = AttoDeployReceiptV1.issue(entry.issued);
            if (next == 0) return head(AttoDeployRouteV1.RESOURCE_LIMIT);
            entry.issued = next;
            return head(AttoDeployRouteV1.OK) + "operation\t" + entry.operation(next) + "\n";
        }
        if (fields.length < 5 || !number(fields[3]) || !number(fields[4]) || capped(fields[4]) == 0) return MALFORMED;
        boolean own = own(entry, fields[3]);
        long sequence = capped(fields[4]);
        if (!own && entry.by != null && entry.by.operation().equals(fields[3] + ":" + fields[4])) return recall(entry, fields);
        if (verb.equals("receipt") && fields.length == 5) {
            int admitted = admit(entry, own, sequence, null);
            return admitted == AttoDeployReceiptV1.REPLAY ? text(entry, kept(entry, sequence), true)
                    : nothing(admitted == AttoDeployReceiptV1.RUN ? AttoDeployRouteV1.OUTCOME_UNKNOWN : refusal(admitted), null);
        }
        if (verb.equals("canary-cancel") && fields.length == 5)
            return submit(entry, own, sequence, verb, verb, new AttoDeployTargetV1.Change.CancelCanary(), 0);
        if (fields.length < 6 || !number(fields[5])) return MALFORMED;
        AttoDeployTargetV1.Change change = null;
        switch (verb) {
            case "traffic" -> {
                if (fields.length == 7 && number(fields[6]) && capped(fields[6]) <= AttoDeployRouteV1.BUCKETS)
                    change = new AttoDeployTargetV1.Change.SetTraffic((int) capped(fields[6]));
            }
            case "promote" -> { if (fields.length == 6) change = new AttoDeployTargetV1.Change.Promote(); }
            case "abort" -> { if (fields.length == 6) change = new AttoDeployTargetV1.Change.Abort(); }
            case "canary-continue" -> { if (fields.length == 6) change = new AttoDeployTargetV1.Change.ContinueCanary(); }
            case "restore" -> {
                if (fields.length == 7 && number(fields[6])) change = new AttoDeployTargetV1.Change.Restore(capped(fields[6]));
            }
            case "canary-start" -> {
                AttoDeployTargetV1.CanaryPolicy policy = fields.length == 8 ? policy(fields[6], fields[7]) : null;
                if (policy != null) change = new AttoDeployTargetV1.Change.StartCanary(policy);
            }
            default -> { }
        }
        if (change == null) return MALFORMED;
        String request = verb + "\t" + String.join("\t", List.of(fields).subList(5, fields.length));
        return submit(entry, own, sequence, request, verb, change, capped(fields[5]));
    }

    /** What may follow the path, each once: {@code argument:N}, {@code drain:cancel} or {@code drain:roll-back}, and {@code signature:HEX}. */
    private record StageOptions(int keyArgument, AttoDeployTargetV1.Drain drain, String signature) {
        private static final String SIGNATURE = "signature:", ARGUMENT = "argument:";

        static StageOptions of(List<String> options) {
            int argument = 0;
            var drain = AttoDeployTargetV1.Drain.DEFAULT;
            String signature = "";
            for (String option : options) {
                if (signature.isEmpty() && option.startsWith(SIGNATURE) && option.length() > SIGNATURE.length()) signature = option.substring(SIGNATURE.length());
                else if (drain == AttoDeployTargetV1.Drain.DEFAULT && option.equals("drain:cancel")) drain = AttoDeployTargetV1.Drain.CANCEL;
                else if (drain == AttoDeployTargetV1.Drain.DEFAULT && option.equals("drain:roll-back")) drain = AttoDeployTargetV1.Drain.ROLL_BACK;
                else if (argument == 0 && option.startsWith(ARGUMENT) && number(option.substring(ARGUMENT.length())))
                    argument = (int) Math.min(capped(option.substring(ARGUMENT.length())), Integer.MAX_VALUE);
                else return null;
                if (option.startsWith(ARGUMENT) && argument == 0) return null;
            }
            return new StageOptions(argument, drain, signature);
        }
    }

    private CompletableFuture<String> stage(String[] fields) {
        // Neither the path nor the signature is part of what identifies a request, as in the native endpoint.
        if (fields.length < 8 || fields.length > MAXIMUM_FIELDS || !number(fields[3]) || !number(fields[4]) || capped(fields[4]) == 0 || !number(fields[5])
                || !fields[6].matches("[0-9a-f]{64}") || !fields[7].startsWith("/")) return CompletableFuture.completedFuture(MALFORMED);
        StageOptions options = StageOptions.of(List.of(fields).subList(8, fields.length));
        if (options == null) return CompletableFuture.completedFuture(MALFORMED);
        Entry entry = entry(fields[2]);
        if (entry == null) return CompletableFuture.completedFuture(nothing(AttoDeployRouteV1.INVALID_ARGUMENT, "unknown cohort"));
        String signature = options.signature();
        // Before the operation ID, so that a refusal does not use it up.
        if (trust == null && !signature.isEmpty()) return CompletableFuture.completedFuture(
                nothing(AttoDeployRouteV1.INVALID_ARGUMENT, "no keys are trusted here, so the signature cannot be checked"));
        if (!allowed(entry, fields[6], signature)) return CompletableFuture.completedFuture(nothing(AttoDeployRouteV1.INVALID_ARTIFACT,
                signature.isEmpty() ? "only signed images are taken here" : "no trusted key signed this image for this cohort"));
        boolean own = own(entry, fields[3]);
        long sequence = capped(fields[4]), epoch = capped(fields[5]);
        String sha256 = fields[6], request = "stage\t" + epoch + "\t" + sha256 + "\t" + options.keyArgument() + "\t" + options.drain();
        // A request that is known or bound to be refused loads nothing.
        if (admit(entry, own, sequence, request) != AttoDeployReceiptV1.RUN)
            return CompletableFuture.completedFuture(submit(entry, own, sequence, request, "stage", null, epoch));
        if (entry.target.state().epoch() != epoch) return CompletableFuture.completedFuture(nothing(AttoDeployRouteV1.STALE_EPOCH, null));
        CompletableFuture<Path> file = CompletableFuture.completedFuture(Path.of(fields[7]));
        boolean kept = store != null && entry.target instanceof AttoRestartDeployTargetV1;
        if (kept) {
            staging = sha256;
            file = file.thenApplyAsync(path -> {
                try {
                    return store.keep(path, sha256);
                } catch (AttoDeployStoreV1.UnusableImage unusable) {
                    throw new CompletionException(unusable);
                } catch (IOException failure) {
                    throw new NotStored(failure);
                }
            }, AttoDeployEndpointV1::offPoll).thenApplyAsync(copy -> copy, this::onPoll);
        }
        // All but the copying runs on the polling thread, like every other change.
        return file.thenCompose(path -> entry.target.load(path, sha256)).handleAsync((image, failure) -> {
            if (failure != null) {
                staging = null;
                if (kept) storeChanged = sweep = true;
                return CompletableFuture.completedFuture(nothing(cause(failure) instanceof NotStored ? AttoDeployRouteV1.RESOURCE_LIMIT : AttoDeployRouteV1.INVALID_ARTIFACT,
                        String.valueOf(cause(failure).getMessage())));
            }
            Version version = new Version(sha256, signature);
            // What this version saves outlives the process, so the next one must know of it first.
            boolean outlives = kept && ((AttoRestartDeployTargetV1) entry.target).stateOutlivesProcess();
            return (outlives ? recordTrial(entry, version) : CompletableFuture.<String>completedFuture(null)).thenApply(fault -> {
                staging = null;
                entry.images.put(image, version);
                if (fault == null) return submit(entry, own, sequence, request, "stage", new AttoDeployTargetV1.Change.Stage(image, options.keyArgument(), options.drain()), epoch);
                // The target has not seen it, so it only has to be unloaded.
                ticks = true;
                nextTick = now();
                return nothing(AttoDeployRouteV1.RESOURCE_LIMIT, fault);
            });
        }, this::onPoll).thenCompose(answer -> answer);
    }

    private static final class NotStored extends RuntimeException {
        private static final long serialVersionUID = 1;
        NotStored(IOException failure) { super("the version could not be stored: " + failure, failure); }
    }

    /** Runs the step in the next round of {@link #poll}. Any thread may call this. */
    private void onPoll(Runnable step) {
        steps.add(step);
        selector.wakeup();
    }

    private String submit(Entry entry, boolean own, long sequence, String request, String kind, AttoDeployTargetV1.Change change, long epoch) {
        int admitted = admit(entry, own, sequence, request);
        if (admitted == AttoDeployReceiptV1.REPLAY) return text(entry, kept(entry, sequence), true);
        if (admitted != AttoDeployReceiptV1.RUN) return nothing(refusal(admitted), null);
        entry.high = sequence; // first: whatever happens now, this ID is used up
        AttoDeployTargetV1.Outcome outcome;
        try {
            String unsupported = change instanceof AttoDeployTargetV1.Change.Stage stage && !entry.target.choosesAndDrains()
                    ? stage.unsupported(entry.type) : null;
            outcome = unsupported != null ? AttoDeployTargetV1.Outcome.refused(AttoDeployRouteV1.INVALID_ARGUMENT, unsupported)
                    : entry.target.run(change, epoch);
        } catch (RuntimeException failure) {
            outcome = AttoDeployTargetV1.Outcome.refused(AttoDeployRouteV1.RESOURCE_LIMIT, String.valueOf(failure.getMessage()));
        }
        if (outcome.status() == AttoDeployRouteV1.OK && !kind.equals("canary-continue")) {
            boolean promotes = kind.equals("promote") || kind.equals("canary-start");
            entry.promoting = promotes ? new AttoDeployStoreV1.Promotion(entry.operation(sequence), kind, Long.toString(epoch)) : null;
        }
        AttoDeployTargetV1.State s = entry.target.state();
        // The receipt must not keep a retired image alive.
        Receipt receipt = new Receipt(sequence, request, kind, outcome, new AttoDeployTargetV1.State(s.epoch(), s.candidateBps(), null, null,
                s.stableMembers(), s.candidateMembers(), s.stableUnhealthy(), s.candidateUnhealthy(), s.canary()));
        entry.receipts[(int) AttoDeployReceiptV1.slot(sequence, RECEIPT_CAPACITY)] = receipt;
        String reply = text(entry, receipt, false);
        tick();
        return reply;
    }

    private static final String BEFORE_RESTART = "\nbefore_restart\t1\n";

    /**
     * The one receipt that outlives its process: that of the promotion in the record.
     * It is written together with the version, so it is there exactly if the promotion is.
     */
    private static String recall(Entry entry, String[] fields) {
        AttoDeployStoreV1.Promotion by = entry.by;
        boolean lookup = fields[1].equals("receipt") && fields.length == 5;
        // The record does not hold the steps of a canary, so one that is sent again cannot be compared.
        if (fields[1].equals("canary-start") && by.kind().equals("canary-start"))
            return nothing(AttoDeployRouteV1.OUTCOME_UNKNOWN, "this canary ran before a restart; look its receipt up");
        if (!lookup && !(fields.length == 6 && fields[1].equals(by.kind()) && fields[5].equals(by.epoch())))
            return nothing(AttoDeployRouteV1.OPERATION_CONFLICT, null);
        return head(AttoDeployRouteV1.OK) + "ran\t1\nreplayed\t1\nkind\t" + by.kind() + "\noperation\t" + by.operation()
                + "\nresult\t" + STATUS[AttoDeployRouteV1.OK] + BEFORE_RESTART
                + "stable\t" + image(entry, entry.target.state().stable(), "host") + "\n" + afterRestart(entry);
    }

    private static boolean own(Entry entry, String space) { return Long.toUnsignedString(entry.namespace).equals(space); }

    /** @param request null matches any */
    private static int admit(Entry entry, boolean own, long sequence, String request) {
        Receipt kept = kept(entry, sequence);
        return AttoDeployReceiptV1.admit(own, sequence, entry.issued, entry.high, kept != null,
                kept != null && (request == null || kept.request().equals(request)));
    }

    private static Receipt kept(Entry entry, long sequence) {
        Receipt kept = entry.receipts[(int) AttoDeployReceiptV1.slot(sequence, RECEIPT_CAPACITY)];
        return kept != null && kept.sequence() == sequence ? kept : null;
    }

    private static int refusal(int admitted) {
        return switch (admitted) {
            case AttoDeployReceiptV1.CONFLICT -> AttoDeployRouteV1.OPERATION_CONFLICT;
            case AttoDeployReceiptV1.EXPIRED -> AttoDeployRouteV1.RECEIPT_EXPIRED;
            case AttoDeployReceiptV1.UNKNOWN -> AttoDeployRouteV1.OUTCOME_UNKNOWN;
            default -> AttoDeployRouteV1.INVALID_ARGUMENT;
        };
    }

    private static String text(Entry entry, Receipt receipt, boolean replayed) {
        AttoDeployTargetV1.Outcome outcome = receipt.outcome();
        AttoDeployTargetV1.State after = receipt.after();
        String text = head(outcome.status()) + "ran\t1\nreplayed\t" + (replayed ? 1 : 0) + "\nkind\t" + receipt.kind()
                + "\noperation\t" + entry.operation(receipt.sequence()) + "\nresult\t" + STATUS[outcome.status()]
                + "\nepoch\t" + after.epoch() + "\ncandidate_bps\t" + after.candidateBps()
                + "\nmembers\t" + (after.stableMembers() + after.candidateMembers()) + "\non_candidate\t" + after.candidateMembers()
                + "\nmoved_to_candidate\t" + outcome.movedToCandidate() + "\nmoved_to_stable\t" + outcome.movedToStable() + "\n";
        if (receipt.kind().equals("restore")) text += "restored\t" + outcome.restored() + "\ncarried\t" + outcome.carried() + "\n";
        if (outcome.reason() != null) text += "reason\t" + oneLine(outcome.reason()) + "\n";
        return text;
    }

    private static String image(Entry entry, Object image, String none) {
        Version version = image == null ? null : entry.images.get(image);
        return version != null ? version.sha256() : image == null ? none : "unknown";
    }

    private volatile String mainCode;
    private final String runtimeCode = AttoRuntimeCodeV1.sha256();

    /** What the compiler says that the program's code outside its actors is, a SHA-256. {@code inspect} shows it. */
    public void mainCode(String sha256) {
        if (!sha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("not a SHA-256: " + oneLine(sha256));
        mainCode = sha256;
    }

    private static void code(StringBuilder text, String key, String sha256) {
        if (sha256 != null) put(text, key, sha256);
    }

    private String inspect() {
        StringBuilder text = new StringBuilder(head(AttoDeployRouteV1.OK));
        put(text, "pid", ProcessHandle.current().pid());
        code(text, "main_code", mainCode);
        code(text, "runtime_code", runtimeCode);
        put(text, "held_canary", 1);
        put(text, "rollout_key", 1);
        put(text, "drain_policy", 1);
        put(text, "restore", 1);
        put(text, "images", entries.stream().mapToInt(entry -> entry.images.size()).sum());
        for (Entry entry : entries) {
            AttoDeployTargetV1.State state = entry.target.state();
            put(text, "cohort", entry.name);
            put(text, "actor_type", entry.type);
            put(text, "epoch", state.epoch());
            put(text, "trusted_keys", trust == null ? 0 : trust.size());
            put(text, "candidate_bps", state.candidateBps());
            put(text, "members", state.stableMembers() + state.candidateMembers());
            put(text, "on_candidate", state.candidateMembers());
            put(text, "stable_unhealthy", state.stableUnhealthy());
            put(text, "candidate_unhealthy", state.candidateUnhealthy());
            if (state.drained() != null) {
                put(text, "draining", state.drained().draining());
                put(text, "receives_cancelled", state.drained().receivesCancelled());
                put(text, "messages_lost", state.drained().messagesLost());
            }
            if (!state.arguments().isEmpty()) put(text, "arguments", state.arguments());
            put(text, "stable", image(entry, state.stable(), "host"));
            put(text, "candidate", image(entry, state.candidate(), "none"));
            code(text, "stable_code", entry.target.code(false));
            if (state.candidate() != null) code(text, "candidate_code", entry.target.code(true));
            if (state.candidate() != null && state.keyArgument() != 0) put(text, "key", "argument:" + state.keyArgument());
            if (state.candidate() != null && state.drain() != AttoDeployTargetV1.Drain.DEFAULT)
                put(text, "drain", state.drain() == AttoDeployTargetV1.Drain.CANCEL ? "cancel" : "roll-back");
            text.append(afterRestart(entry));
            AttoDeployTargetV1.Canary canary = state.canary();
            if (canary == null) continue;
            put(text, "canary", canary.phase().name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'));
            put(text, "canary_step", canary.step() + "/" + canary.steps());
            put(text, "canary_samples", canary.samples());
            put(text, "canary_failures", canary.failures());
            if (canary.held()) put(text, "canary_waiting", canary.waiting() ? 1 : 0);
        }
        return text.toString();
    }

    private static void put(StringBuilder text, String key, Object value) {
        text.append(key).append('\t').append(value).append('\n');
    }

    private static boolean number(String text) {
        if (!text.matches("[0-9]{1,20}")) return false;
        try {
            Long.parseUnsignedLong(text);
            return true;
        } catch (NumberFormatException tooLarge) {
            return false;
        }
    }

    private static long capped(String number) {
        long value = Long.parseUnsignedLong(number);
        return value < 0 ? Long.MAX_VALUE : value;
    }

    /** {@code 100,1000,10000} and {@code samples,milliseconds,failures}, then {@code ,held} if wanted. */
    private static AttoDeployTargetV1.CanaryPolicy policy(String steps, String limits) {
        boolean held = limits.endsWith(",held");
        List<Integer> shares = new ArrayList<>();
        for (String step : steps.split(",", -1)) {
            if (!number(step) || capped(step) > AttoDeployRouteV1.BUCKETS
                    || shares.size() == AttoDeployTargetV1.CanaryPolicy.MAXIMUM_STEPS) return null;
            shares.add((int) capped(step));
        }
        String[] numbers = (held ? limits.substring(0, limits.length() - ",held".length()) : limits).split(",", -1);
        for (String limit : numbers) if (!number(limit)) return null;
        return numbers.length == 3 ? new AttoDeployTargetV1.CanaryPolicy(shares, capped(numbers[0]), capped(numbers[1]), capped(numbers[2]), held) : null;
    }

    public Path path() { return path; }

    /** Stop serving, finish what has to be stored, and remove the socket. Running canaries stop where they are. */
    @Override public void close() throws IOException {
        if (!listener.isOpen()) return;
        try {
            if (client != null) client.channel.close();
            accepting.interestOps(0);
            step();
            if (store != null) {
                tick(); // a canary may have promoted its version
                CompletableFuture<Void> last = store();
                while (!last.isDone()) {
                    selector.select();
                    step();
                }
            }
        } finally {
            selector.close();
            listener.close();
            Files.deleteIfExists(path);
            if (lockFile != null) lockFile.close(); // the lock's file stays: removing it could let two processes lock different ones
            if (store != null) store.close();
        }
    }
}
