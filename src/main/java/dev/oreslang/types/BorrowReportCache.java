package dev.oreslang.types;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Content-addressed per-source-file cache for {@link BorrowReportV1} output.
 *
 * <p>Key: SHA-256 over a domain tag, the compiler identity, the stated git SHA,
 * the source path and the source bytes, each length-prefixed. The compiler
 * identity is the SHA-256 of the class files (sorted by relative path) or jar
 * this class was loaded from, so a rebuilt compiler never reuses an entry.
 * Entries are {@code <dir>/<k0k1>/<key>.jsonl}; the first line names the key and
 * a mismatched or unreadable entry is a miss. Writes go through a temp file and
 * an atomic move, so concurrent exports never observe a torn entry. No mtimes.
 */
final class BorrowReportCache {
    private static final String DOMAIN = "atto-java-borrow-report-cache-v1";
    private static final String HEADER = "#atto-borrow-report-cache-key ";

    private final Path dir;
    private final byte[] identity;
    private int hits;
    private int misses;

    BorrowReportCache(Path dir) throws IOException {
        this(dir, compilerIdentity());
    }

    BorrowReportCache(Path dir, byte[] identity) throws IOException {
        this.dir = dir;
        this.identity = identity.clone();
        Files.createDirectories(dir);
    }

    int hits() { return hits; }

    int misses() { return misses; }

    String report(byte[] source, String path, String gitSha, Supplier<String> compute) {
        return report(source, path, gitSha, false, compute);
    }

    String report(byte[] source, String path, String gitSha, boolean strict, Supplier<String> compute) {
        String key = key(source, path, gitSha, strict);
        Path entry = dir.resolve(key.substring(0, 2)).resolve(key + ".jsonl");
        String cached = read(entry, key);
        if (cached != null) {
            hits++;
            return cached;
        }
        misses++;
        String report = compute.get();
        try {
            write(entry, key, report);
        } catch (IOException | UncheckedIOException ignored) {
            // A failed write only costs a later miss; it never changes output.
        }
        return report;
    }

    String key(byte[] source, String path, String gitSha) { return key(source, path, gitSha, false); }

    private String key(byte[] source, String path, String gitSha, boolean strict) {
        MessageDigest digest = sha256();
        field(digest, DOMAIN.getBytes(StandardCharsets.UTF_8));
        field(digest, identity);
        field(digest, gitSha.getBytes(StandardCharsets.UTF_8));
        field(digest, path.getBytes(StandardCharsets.UTF_8));
        if (strict) field(digest, "strict-atto-standalone".getBytes(StandardCharsets.UTF_8));
        field(digest, source);
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String read(Path entry, String key) {
        try {
            if (!Files.isRegularFile(entry)) return null;
            String text = Files.readString(entry, StandardCharsets.UTF_8);
            String header = HEADER + key + "\n";
            if (!text.startsWith(header)) return null;
            return text.substring(header.length());
        } catch (IOException | UncheckedIOException e) {
            return null;
        }
    }

    private static void write(Path entry, String key, String report) throws IOException {
        Files.createDirectories(entry.getParent());
        Path tmp = Files.createTempFile(entry.getParent(), "." + key, ".tmp");
        try {
            Files.writeString(tmp, HEADER + key + "\n" + report, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, entry, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, entry, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** SHA-256 of the class files or jar the compiler was loaded from. */
    static byte[] compilerIdentity() throws IOException {
        Path location;
        try {
            location = Path.of(BorrowReportCache.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException | NullPointerException | SecurityException e) {
            throw new IOException("cannot locate the compiler classes for the cache key", e);
        }
        MessageDigest digest = sha256();
        if (Files.isRegularFile(location)) {
            field(digest, Files.readAllBytes(location));
            return digest.digest();
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(location)) {
            walk.filter(Files::isRegularFile).forEach(files::add);
        }
        files.sort(null);
        for (Path file : files) {
            field(digest, location.relativize(file).toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8));
            field(digest, Files.readAllBytes(file));
        }
        return digest.digest();
    }

    private static void field(MessageDigest digest, byte[] bytes) {
        long n = bytes.length;
        for (int i = 0; i < 8; i++) digest.update((byte) (n >>> (8 * i)));
        digest.update(bytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
