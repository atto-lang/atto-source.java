package dev.oreslang.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Counters of one directly compiled, covered program, and the run document
 * they become (atto-coverage run, version 1).
 *
 * <p>Generated code calls {@link #hit} with a constant ordinal: the position of
 * the site in the map written by the compiler. Nothing is looked up, generated
 * or loaded while the guest runs. Counting is thread-safe.
 */
public final class AttoCoverageCountersV1 {
    /** The largest u32. A count that reaches it is no longer exact. */
    public static final long SATURATED = 0xffff_ffffL;

    private static final Pattern ARTIFACT = Pattern.compile("(\"artifact_sha256\":\")[0-9a-f]{64}\"");
    private static final int MAX_MAP_BYTES = 256 * 1024 * 1024;

    private final AtomicLongArray hits;
    private final String build;

    /** {@code build}: {@link #buildDigest} of the map this program was compiled with. */
    public AttoCoverageCountersV1(int sites, String build) {
        this.hits = new AtomicLongArray(sites);
        this.build = build;
    }

    public void hit(int site) { hits.incrementAndGet(site); }

    /**
     * Run the guest once and write its run document, also when it fails.
     * The arguments are checked before the guest starts.
     *
     * @return the guest's exit status
     */
    public int run(String[] args, LongSupplier guest) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("usage: MAP.json RUN.json TEST_ID");
        Path mapFile = Path.of(args[0]), runFile = Path.of(args[1]);
        requireTestId(args[2]);
        if (Files.size(mapFile) > MAX_MAP_BYTES) throw new IOException("E_COVERAGE_MAP: map is too large");
        String map = Files.readString(mapFile);
        if (!buildDigest(map).equals(build))
            throw new IOException("E_COVERAGE_MAP: " + mapFile + " does not belong to this program");
        for (int i = 0; i < hits.length(); i++) hits.set(i, 0);
        Throwable failure = null;
        int status = 0;
        try { status = Math.toIntExact(guest.getAsLong()); }
        catch (Throwable e) { failure = e; }
        try {
            Files.writeString(runFile, runDocument(sha256(map), args[2], snapshot(), failure == null),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException e) {
            if (failure == null) throw e;
            failure.addSuppressed(e);
        }
        if (failure instanceof RuntimeException e) throw e;
        if (failure instanceof Error e) throw e;
        return status;
    }

    private long[] snapshot() {
        long[] counts = new long[hits.length()];
        for (int i = 0; i < counts.length; i++) counts[i] = hits.get(i);
        return counts;
    }

    /**
     * Digest of a map without its artifact digest. The program carries this
     * value; it cannot carry the digest of its own class files.
     */
    public static String buildDigest(String map) {
        return sha256(ARTIFACT.matcher(map).replaceFirst("$1\""));
    }

    public static void requireTestId(String testId) {
        if (testId.isEmpty() || testId.length() > 200 || testId.chars().anyMatch(c -> c < 0x20 || c > 0x7e || c == '"' || c == '\\'))
            throw new IllegalArgumentException("E_COVERAGE_TEST_ID: expected 1 to 200 printable ASCII characters without quotes or backslashes");
    }

    /** {@code hits} in map order. {@code passed}: the program ended without an uncaught failure. */
    public static String runDocument(String mapId, String testId, long[] hits, boolean passed) {
        requireTestId(testId);
        // The largest count is reserved for "lost", which a complete run may not claim.
        boolean complete = true;
        StringBuilder counts = new StringBuilder("[");
        for (int i = 0; i < hits.length; i++) {
            long count = Math.min(hits[i], SATURATED);
            complete &= count < SATURATED;
            if (i > 0) counts.append(',');
            counts.append(count);
        }
        return "{\"version\":1,\"run_id\":\"" + testId + "@" + UUID.randomUUID() + "\",\"map_id\":\"" + mapId
            + "\",\"test_id\":\"" + testId + "\",\"complete\":" + complete + ",\"passed\":" + passed
            + ",\"lost_events\":0,\"hits\":" + counts + "]}\n";
    }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
