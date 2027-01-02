package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/**
 * Executes the SHARED stdlib actor-per-key shard module (atto-common-source
 * stdlib/core/shard_route.atto, vendored byte for byte) as a real Truffle
 * guest, against the shared conformance vectors, a BigInteger reference and
 * this runtime's own {@code TheatreShardIndexV1}.
 */
class AttoStdlibShardRouteGuestTest {
    private static final String MODULE_SHA256 =
            "1d2ed40845a92754f23946cf031404d60084946f108042758368cc660a5eff73";
    private static final String VECTORS_SHA256 =
            "f67062a5c35f230aae42750acfcf5f264fec131d8fd160b05bab2a7ae9e926fd";

    private record Case(String digest, long count, long index) {
        /** {@code shard_index_v1(count, w0..w7)}, w0 most significant. */
        String call() {
            StringBuilder call = new StringBuilder("shard_index_v1(").append(count);
            for (int i = 0; i < 64; i += 8) call.append(", ").append(Long.parseLong(digest.substring(i, i + 8), 16));
            return call.append(')').toString();
        }
    }

    private static String resource(String name, String sha256) throws Exception {
        try (InputStream in = AttoStdlibShardRouteGuestTest.class
                .getResourceAsStream("/atto-actor-shard/" + name)) {
            assertNotNull(in, name);
            byte[] bytes = in.readAllBytes();
            assertEquals(sha256, HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(bytes)), name + " differs from the shared copy");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static String module() throws Exception { return resource("shard_route.atto", MODULE_SHA256); }

    /** The module text unchanged, plus a parameterless entry. */
    private static long eval(String module, String body) {
        String guest = module + "\npub fnc main() -> int {\n" + body + "\n}\n";
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, guest,
                    "shard_route_guest.atto").buildLiteral()).asLong();
        }
    }

    /** 0 when the guest agrees on every case, else the 1-based number of the first mismatch. */
    private static long firstMismatch(String module, List<Case> cases) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < cases.size(); i++) {
            body.append("  if ").append(cases.get(i).call()).append(" != ").append(cases.get(i).index())
                    .append(" then return ").append(i + 1).append("; fi\n");
        }
        return eval(module, body.append("  return 0;").toString());
    }

    private static long reference(String digest, long count) {
        return new BigInteger(digest, 16).mod(BigInteger.valueOf(count)).longValueExact();
    }

    private static List<Long> numbers(String csv) {
        List<Long> out = new ArrayList<>();
        for (String part : csv.split(",")) out.add(Long.parseLong(part.strip()));
        return out;
    }

    private static List<Case> vectors() throws Exception {
        String json = resource("shard-index-vectors-v1.json", VECTORS_SHA256);
        Matcher counts = Pattern.compile("\"counts\"\\s*:\\s*\\[([^]]*)]").matcher(json);
        assertEquals(true, counts.find());
        List<Long> shardCounts = numbers(counts.group(1));
        List<Case> cases = new ArrayList<>();
        Matcher vector = Pattern.compile(
                "\"sha256\"\\s*:\\s*\"([0-9a-f]{64})\"\\s*,\\s*\"indices\"\\s*:\\s*\\[([^]]*)]").matcher(json);
        while (vector.find()) {
            List<Long> indices = numbers(vector.group(2));
            assertEquals(shardCounts.size(), indices.size());
            for (int i = 0; i < indices.size(); i++) {
                cases.add(new Case(vector.group(1), shardCounts.get(i), indices.get(i)));
            }
        }
        assertEquals(156, cases.size());
        return cases;
    }

    @Test
    void sharedVectorsExecuteAsGuest() throws Exception {
        List<Case> cases = vectors();
        for (Case c : cases) {
            assertEquals(c.index(), reference(c.digest(), c.count()), "reference");
            assertEquals(c.index(), dev.oreslang.runtime.TheatreShardIndexV1.from_digest(
                    HexFormat.of().parseHex(c.digest()), Math.toIntExact(c.count())), "host routing");
        }
        assertEquals(0, firstMismatch(module(), cases), "first mismatching vector");
    }

    @Test
    void randomDigestsAndCountsMatchTheReference() throws Exception {
        Random random = new Random(0x5eed5eedL);
        long[] edges = {1, 2, 255, 256, 65_536, 999_983, 1L << 30, Integer.MAX_VALUE - 1L, Integer.MAX_VALUE};
        List<Case> cases = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            byte[] digest = new byte[32];
            random.nextBytes(digest);
            String hex = HexFormat.of().formatHex(digest);
            long count = i % 2 == 0 ? edges[(i / 2) % edges.length] : 1L + random.nextInt(Integer.MAX_VALUE);
            cases.add(new Case(hex, count, reference(hex, count)));
        }
        assertEquals(0, firstMismatch(module(), cases), "first mismatching case");
    }

    @Test
    void invalidInputsAndStaleOwnersFailClosedAsGuest() throws Exception {
        String module = module();
        String zeros = ", 0, 0, 0, 0, 0, 0, 0, 0)";
        for (String call : new String[] {
                "shard_index_v1(0" + zeros, "shard_index_v1(-1" + zeros, "shard_index_v1(2147483648" + zeros,
                "shard_index_v1(7, -1, 0, 0, 0, 0, 0, 0, 0)", "shard_index_v1(7, 0, 0, 0, 0, 0, 0, 0, 4294967296)",
                "shard_index_fold_word_v1(7, 0, 7)", "shard_index_fold_word_v1(-1, 0, 7)",
                "shard_index_fold_word_v1(0, 4294967296, 7)"}) {
            assertEquals(-1, eval(module, "  return " + call + ";"), call);
        }
        assertEquals(1, eval(module, "  return shard_placement_accepts(3, 3) ? 1 : 0;"));
        assertEquals(0, eval(module, "  return shard_placement_accepts(2, 3) ? 1 : 0;"));
        assertEquals(0, eval(module, "  return shard_placement_accepts(0, 0) ? 1 : 0;"));
    }

    /** Control: a module that drops one digest bit per word must miss a vector. */
    @Test
    void aModuleThatDropsDigestBitsIsDetected() throws Exception {
        String module = module();
        String broken = module.replace("Integer.div_trunc(w, 256) & 255", "Integer.div_trunc(w, 256) & 127");
        assertNotEquals(module, broken);
        assertNotEquals(0, firstMismatch(broken, vectors()));
    }
}
