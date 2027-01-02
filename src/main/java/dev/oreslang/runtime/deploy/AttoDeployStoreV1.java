package dev.oreslang.runtime.deploy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The files behind a deploy that survives a restart, as atto-source.llvm
 * writes them (AttoDeployStoreV1.h):
 *
 * <p>{@code COHORT.record} says which image the cohort was promoted to.
 * {@code COHORT+SHA256.record} names one that is being tried and may have saved state.
 * {@code SHA256.image} is a copy of each image that is staged, current or
 * recorded. {@code +image} and {@code +record} are being written, and a crash
 * may leave them; no cohort has a name with a plus sign. {@code +lock} is
 * locked for as long as the process uses the directory. Java has no flock, so
 * this does not keep out a program of another backend.</p>
 *
 * <p>Files are flushed and then renamed, so a reader sees an old or a new one.
 * Every method waits for the disk. Any thread may call them.</p>
 */
final class AttoDeployStoreV1 implements AutoCloseable {
    /** The operation that promoted an image: its ID, its kind and the epoch that it expected. */
    record Promotion(String operation, String kind, String epoch) { }

    /**
     * @param build     the build of the program that the image was promoted on
     * @param starts    starts with this image since the last good one, unsigned
     * @param signature empty if nobody had to sign the image
     * @param by        null if it is not known
     */
    record Promoted(String build, String type, String sha256, long starts, String signature, Promotion by) {
        String text() {
            return "atto-deploy-record/1\nbase\t" + build + "\ntype\t" + type + "\nimage\t" + sha256
                    + "\nstarts\t" + Long.toUnsignedString(starts) + (signature.isEmpty() ? "" : "\nsignature\t" + signature)
                    + (by == null ? "" : "\noperation\t" + by.operation() + "\t" + by.kind() + "\t" + by.epoch()) + "\nend\n";
        }
    }

    /** The operator's file is at fault, not the store. */
    static final class UnusableImage extends IOException {
        private static final long serialVersionUID = 1;
        UnusableImage(String why) { super("ATTO_ACTOR_IMAGE: " + why); }
    }

    private static final long MAXIMUM_IMAGE = 256L << 20;
    private static final int CHUNK = 1 << 20, MAXIMUM_RECORD = 1023;
    private static final String RECORD = ".record", IMAGE = ".image";
    /** Numbers as they are written: without leading zeros. */
    private static final Pattern OPERATION = Pattern.compile("(0|[1-9][0-9]*):[1-9][0-9]* (promote|canary-start) (0|[1-9][0-9]*)");
    /** The lock is one of the whole process, and a second channel would end it when it is closed. */
    private static final Set<Object> OPEN = ConcurrentHashMap.newKeySet();

    private final Path directory;
    private final Object key;
    private final FileChannel lock;

    private AttoDeployStoreV1(Path directory, Object key, FileChannel lock) {
        this.directory = directory;
        this.key = key;
        this.lock = lock;
    }

    /** @throws IOException if the directory cannot be used, or is used already */
    static AttoDeployStoreV1 open(Path directory) throws IOException {
        if (!directory.isAbsolute() || !Files.isDirectory(directory) || AttoDeployEndpointV1.shared(Files.getPosixFilePermissions(directory)))
            throw new IOException("the store for promoted versions needs an absolute path of a directory that only this user can enter: " + directory);
        Object key = Files.readAttributes(directory, BasicFileAttributes.class).fileKey();
        IOException used = new IOException("another process uses the store for promoted versions: " + directory);
        if (!OPEN.add(key)) throw used;
        FileChannel lock = null;
        try {
            Path path = directory.resolve("+lock");
            lock = FileChannel.open(path, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            FileLock held = lock.tryLock();
            if (held == null) throw used;
            if (!Files.getOwner(path).equals(Files.getOwner(directory))) throw new IOException("the store for promoted versions belongs to another user: " + directory);
            return new AttoDeployStoreV1(directory, key, lock);
        } catch (IOException | RuntimeException failure) {
            if (lock != null) lock.close();
            OPEN.remove(key);
            throw failure;
        }
    }

    @Override public synchronized void close() throws IOException {
        if (!lock.isOpen()) return;
        lock.close();
        OPEN.remove(key);
    }

    Path image(String sha256) { return directory.resolve(sha256 + IMAGE); }

    /**
     * @return null if there is none
     * @throws IOException if it is damaged or cannot be read
     */
    synchronized Promoted read(String cohort) throws IOException {
        Path path = directory.resolve(cohort + RECORD);
        IOException damaged = new IOException("the record of its stored version is damaged");
        String text;
        try {
            // A pipe would make the open wait.
            if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) throw damaged;
            try (var in = Files.newInputStream(path)) {
                text = new String(in.readNBytes(MAXIMUM_RECORD + 1), StandardCharsets.ISO_8859_1);
            }
        } catch (NoSuchFileException none) {
            return null;
        } catch (IOException unreadable) {
            if (unreadable != damaged) damaged.initCause(unreadable);
            throw damaged;
        }
        String[] words = text.split("[\n\t]", -1);
        // The signature may be missing, and so may the operation.
        int next = words.length > 9 && words[9].equals("signature") ? 11 : 9;
        boolean by = words.length == next + 6;
        if ((words.length == next + 2 || by && OPERATION.matcher(words[next + 1] + " " + words[next + 2] + " " + words[next + 3]).matches()) && text.length() <= MAXIMUM_RECORD && digest(words[6]) && words[8].matches("[0-9]{1,20}")) {
            try {
                // Only the exact bytes that write() produces are accepted.
                if (by) for (String number : (words[next + 1] + ":" + words[next + 3]).split(":")) Long.parseUnsignedLong(number);
                Promoted record = new Promoted(words[2], words[4], words[6], Long.parseUnsignedLong(words[8]), next == 11 ? words[10] : "",
                        by ? new Promotion(words[next + 1], words[next + 2], words[next + 3]) : null);
                if (record.text().equals(text)) return record;
            } catch (NumberFormatException tooLarge) {
                // Damaged.
            }
        }
        throw damaged;
    }

    synchronized void write(String cohort, Promoted record) throws IOException {
        Path incoming = directory.resolve("+record");
        try (FileChannel file = create(incoming)) {
            write(file, ByteBuffer.wrap(record.text().getBytes(StandardCharsets.ISO_8859_1)));
            file.force(true);
        }
        publish(incoming, cohort + RECORD);
    }

    /**
     * Copies exactly the bytes that have this SHA-256.
     *
     * @throws UnusableImage if the file cannot be read or has another digest. Any other exception means that the store cannot be written
     */
    synchronized Path keep(Path from, String sha256) throws IOException {
        if (!Files.isRegularFile(from)) throw new UnusableImage("there is no such file");
        MessageDigest hash = sha256();
        Path incoming = directory.resolve("+image");
        FileChannel source;
        try { source = FileChannel.open(from); } catch (IOException unreadable) { throw new UnusableImage("" + unreadable); }
        try (source; FileChannel copy = create(incoming)) {
            ByteBuffer bytes = ByteBuffer.allocate(CHUNK);
            long length = 0;
            while (true) {
                int count;
                try { count = source.read(bytes.clear()); } catch (IOException unreadable) { throw new UnusableImage("" + unreadable); }
                if (count < 0) break;
                if ((length += count) > MAXIMUM_IMAGE) throw new UnusableImage("the file is too large");
                hash.update(bytes.flip());
                write(copy, bytes.rewind());
            }
            String actual = HexFormat.of().formatHex(hash.digest());
            if (!actual.equals(sha256)) throw new UnusableImage("SHA-256 is " + actual + ", expected " + sha256);
            copy.force(true);
        }
        publish(incoming, sha256 + IMAGE);
        return image(sha256);
    }

    /** Removes the records of other builds, whatever their cohort. An ordinary release replaces what was deployed to the one before it. */
    synchronized void forgetOtherBuilds(String build) throws IOException {
        for (String cohort : names(RECORD)) {
            Promoted record;
            try { record = read(cohort); } catch (IOException damaged) { continue; }
            if (record != null && !record.build().equals(build)) Files.delete(directory.resolve(cohort + RECORD));
        }
        flush();
    }

    /** Removes each image that no record names and the process does not use. */
    synchronized void sweep(Set<String> used) throws IOException {
        List<String> unused = names(IMAGE);
        unused.removeIf(name -> !digest(name) || used.contains(name));
        if (unused.isEmpty()) return;
        Set<String> recorded = new HashSet<>();
        for (String cohort : names(RECORD)) {
            try {
                Promoted record = read(cohort);
                if (record != null) recorded.add(record.sha256());
            } catch (IOException damaged) {
                return; // it might name any of them
            }
        }
        for (String name : unused) if (!recorded.contains(name)) Files.deleteIfExists(image(name));
    }

    /** The name to read and write the record of a version that is being tried. */
    static String triedName(String cohort, String sha256) { return cohort + "+" + sha256; }

    /** The images that the cohort was trying, by their records. */
    synchronized List<String> tried(String cohort) throws IOException {
        return names(RECORD).stream().filter(name -> name.startsWith(cohort + "+")).map(name -> name.substring(cohort.length() + 1))
                .filter(AttoDeployStoreV1::digest).sorted().toList();
    }

    /** Removes a record. It is gone for good before its image may go. */
    synchronized void forget(String name) throws IOException {
        if (Files.deleteIfExists(directory.resolve(name + RECORD))) flush();
    }

    private List<String> names(String extension) throws IOException {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*" + extension)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                names.add(name.substring(0, name.length() - extension.length()));
            }
        } catch (DirectoryIteratorException unreadable) {
            throw unreadable.getCause();
        }
        return names;
    }

    private static boolean digest(String text) { return text.matches("[0-9a-f]{64}"); }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static FileChannel create(Path path) throws IOException {
        return FileChannel.open(path, Set.of(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }

    private static void write(FileChannel file, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) file.write(bytes);
    }

    private void publish(Path incoming, String name) throws IOException {
        Files.move(incoming, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE);
        flush();
    }

    /** Makes the new names last. */
    private void flush() throws IOException {
        try (FileChannel names = FileChannel.open(directory)) { names.force(true); }
    }
}
