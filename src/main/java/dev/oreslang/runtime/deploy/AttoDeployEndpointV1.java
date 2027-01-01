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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The control endpoint for {@code atto-deploy} (one process, one host): a Unix
 * socket that speaks atto-deploy-control/1, as atto-source.llvm documents it in
 * docs/ATTO_DEPLOY_CONTROL_V1.md. It adds no deployment rules.
 *
 * <p>It has no thread. The host calls {@link #poll} again and again from one
 * control thread that runs no actors. Connections are served one after the
 * other; one that stalls is closed after {@link #IO_MILLISECONDS}.</p>
 *
 * <p><b>Authority.</b> The directory of the socket must be private to this user,
 * and the connecting process must run as the same user. Whoever can run programs
 * as that user can deploy. Not a remote or multi-tenant API.</p>
 */
public final class AttoDeployEndpointV1 implements AutoCloseable {
    public static final int MAXIMUM_TARGETS = 64, MAXIMUM_REQUEST = 4096, IO_MILLISECONDS = 2000, TICK_MILLISECONDS = 50;
    private static final String PROTOCOL = "atto-deploy-control/1";
    private static final int MAXIMUM_FIELDS = 9, RECEIPT_CAPACITY = 32;
    private static final String[] STATUS = {"OK", "INVALID_ARTIFACT", "INCOMPATIBLE", "STALE_EPOCH", "BUSY", "NO_CANDIDATE",
            "BAD_MEMBER", "INVALID_ARGUMENT", "RESOURCE_LIMIT", "ROLLBACK_UNAVAILABLE", "NO_ELIGIBLE_ROUTE",
            "OPERATION_CONFLICT", "RECEIPT_EXPIRED", "OUTCOME_UNKNOWN"};
    // Nothing is stored, so the next process runs the version it is built with.
    private static final String AFTER_RESTART = "after_restart\thost\n";

    private record Receipt(long sequence, String request, String kind, AttoDeployTargetV1.Outcome outcome, AttoDeployTargetV1.State after) { }

    private static final class Entry {
        final String name, type;
        final AttoDeployTargetV1 target;
        final Map<Object, String> images = new IdentityHashMap<>();
        /** Another process or an earlier run never has this number. */
        final long namespace = new SecureRandom().nextLong() | 1;
        long issued, high;
        final Receipt[] receipts = new Receipt[RECEIPT_CAPACITY];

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
    private final List<Entry> entries = new ArrayList<>();
    private final Queue<Runnable> steps = new ConcurrentLinkedQueue<>();
    private Client client;
    private boolean ticks;
    private long nextTick;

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

    private static boolean shared(Set<PosixFilePermission> permissions) {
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
     * Offer a target under a name.
     *
     * @param name 1 to 63 letters, digits, dots, dashes or underscores
     * @return false if the name is taken or cannot be used, or there are too many
     */
    public boolean add(String name, String actorType, AttoDeployTargetV1 target) {
        Objects.requireNonNull(target, "target");
        if (!name.matches("[A-Za-z0-9._-]{1,63}") || !actorType.matches("[A-Za-z0-9._]{1,127}")
                || entries.size() == MAXIMUM_TARGETS || entry(name) != null) return false;
        entries.add(new Entry(name, actorType, target));
        return true;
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
            if (wait > 0) selector.select(wait); else selector.selectNow();
            selector.selectedKeys().clear();
            for (Runnable step; (step = steps.poll()) != null; ) step.run();
            if (client == null) accept();
            if (client != null) serve();
            if (ticks && now() - nextTick >= 0) tick();
        } while (now() - end < 0);
    }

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
                client.answer = answer(request.split("\t", -1));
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
                for (Object image : List.copyOf(entry.images.keySet())) {
                    if (image == state.stable() || image == state.candidate()) continue;
                    if (entry.target.retire(image)) entry.images.remove(image); else more = true;
                }
            } catch (RuntimeException failure) {
                more = true; // the other cohorts go on, and this one is asked again
            }
        }
        ticks = more;
        nextTick = now() + TICK_MILLISECONDS;
    }

    // ---- Requests ----

    private static String head(int status) { return PROTOCOL + "\t" + status + "\t" + STATUS[status] + "\n"; }
    private static String nothing(int status, String error) {
        return head(status) + "ran\t0\n" + (error == null ? "" : "error\t" + oneLine(error) + "\n");
    }
    private static String oneLine(String text) { return text.replaceAll("\\p{Cntrl}", " "); }

    private CompletableFuture<String> answer(String[] fields) {
        if (fields.length > 1 && fields[0].equals(PROTOCOL) && fields[1].equals("stage")) return stage(fields);
        return CompletableFuture.completedFuture(answerNow(fields));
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

    private CompletableFuture<String> stage(String[] fields) {
        // The path is not part of what identifies a request, as in the native endpoint.
        if (fields.length != 8 || !number(fields[3]) || !number(fields[4]) || capped(fields[4]) == 0 || !number(fields[5])
                || !fields[6].matches("[0-9a-f]{64}") || !fields[7].startsWith("/")) return CompletableFuture.completedFuture(MALFORMED);
        Entry entry = entry(fields[2]);
        if (entry == null) return CompletableFuture.completedFuture(nothing(AttoDeployRouteV1.INVALID_ARGUMENT, "unknown cohort"));
        boolean own = own(entry, fields[3]);
        long sequence = capped(fields[4]), epoch = capped(fields[5]);
        String sha256 = fields[6], request = "stage\t" + epoch + "\t" + sha256;
        // A request that is known or bound to be refused loads nothing.
        if (admit(entry, own, sequence, request) != AttoDeployReceiptV1.RUN)
            return CompletableFuture.completedFuture(submit(entry, own, sequence, request, "stage", null, epoch));
        if (entry.target.state().epoch() != epoch) return CompletableFuture.completedFuture(nothing(AttoDeployRouteV1.STALE_EPOCH, null));
        CompletableFuture<Object> loading;
        try {
            loading = entry.target.load(Path.of(fields[7]), sha256);
        } catch (RuntimeException failure) {
            loading = CompletableFuture.failedFuture(failure);
        }
        // The rest runs on the polling thread, like every other change.
        return loading.handleAsync((image, failure) -> {
            if (failure != null) {
                Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
                return nothing(AttoDeployRouteV1.INVALID_ARTIFACT, String.valueOf(cause.getMessage()));
            }
            entry.images.put(image, sha256);
            return submit(entry, own, sequence, request, "stage", new AttoDeployTargetV1.Change.Stage(image), epoch);
        }, this::onPoll);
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
            outcome = entry.target.run(change, epoch);
        } catch (RuntimeException failure) {
            outcome = AttoDeployTargetV1.Outcome.refused(AttoDeployRouteV1.RESOURCE_LIMIT, String.valueOf(failure.getMessage()));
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
        if (outcome.reason() != null) text += "reason\t" + oneLine(outcome.reason()) + "\n";
        return receipt.kind().equals("promote") ? text + "stable\t" + image(entry, entry.target.state().stable(), "host") + "\n" + AFTER_RESTART : text;
    }

    private static String image(Entry entry, Object image, String none) {
        return image == null ? none : entry.images.getOrDefault(image, "unknown");
    }

    private String inspect() {
        StringBuilder text = new StringBuilder(head(AttoDeployRouteV1.OK));
        put(text, "pid", ProcessHandle.current().pid());
        put(text, "held_canary", 1);
        put(text, "images", entries.stream().mapToInt(entry -> entry.images.size()).sum());
        for (Entry entry : entries) {
            AttoDeployTargetV1.State state = entry.target.state();
            put(text, "cohort", entry.name);
            put(text, "actor_type", entry.type);
            put(text, "epoch", state.epoch());
            put(text, "candidate_bps", state.candidateBps());
            put(text, "members", state.stableMembers() + state.candidateMembers());
            put(text, "on_candidate", state.candidateMembers());
            put(text, "stable_unhealthy", state.stableUnhealthy());
            put(text, "candidate_unhealthy", state.candidateUnhealthy());
            put(text, "stable", image(entry, state.stable(), "host"));
            put(text, "candidate", image(entry, state.candidate(), "none"));
            text.append(AFTER_RESTART);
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

    /** Stop serving and remove the socket. Running canaries stop where they are. */
    @Override public void close() throws IOException {
        if (!listener.isOpen()) return;
        if (client != null) client.channel.close();
        selector.close();
        listener.close();
        Files.deleteIfExists(path);
        if (lockFile != null) lockFile.close(); // the lock's file stays: removing it could let two processes lock different ones
    }
}
