package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/**
 * Executes the SHARED stdlib hot-deploy routing module
 * (atto-common-source stdlib/core/deploy_route.atto, vendored byte for byte in
 * test resources and compared to the shared copy in CI) as a real Truffle
 * guest. Every result must equal the shared normative vectors and an
 * independent Java splitmix64 reference.
 */
class AttoStdlibDeployRouteGuestTest {

    private static String resource(String name) throws IOException {
        try (InputStream in = AttoStdlibDeployRouteGuestTest.class
                .getResourceAsStream("/atto-hot-deploy/" + name)) {
            assertTrue(in != null, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Shared module text unchanged, plus a parameterless entry. */
    private static long eval(String module, String mainBody) {
        String guest = module + "\npub fnc main() -> int {\n  return " + mainBody + ";\n}\n";
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, guest,
                    "deploy_route_guest.atto").buildLiteral()).asLong();
        }
    }

    private static long reference(long salt, long key) {
        long z = (key ^ salt) + 0x9e3779b97f4a7c15L;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        z ^= z >>> 31;
        return Long.remainderUnsigned(z, 10000L);
    }

    private static String bucketCall(long salt, long key) {
        return "deploy_bucket_v1(" + (salt >>> 32) + ", " + (salt & 0xffffffffL) + ", "
                + (key >>> 32) + ", " + (key & 0xffffffffL) + ")";
    }

    @Test
    void sharedVectorsExecuteAsGuest() throws IOException {
        String module = resource("deploy_route.atto");
        List<long[]> vectors = new ArrayList<>();
        for (String line : resource("bucket-vectors-v1.txt").split("\n")) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] f = line.split(" ");
            vectors.add(new long[] {Long.parseUnsignedLong(f[0], 16),
                    Long.parseUnsignedLong(f[1], 16), Long.parseLong(f[2])});
        }
        assertTrue(vectors.size() >= 32);
        for (long[] v : vectors) {
            assertEquals(v[2], reference(v[0], v[1]), "reference");
            assertEquals(v[2], eval(module, bucketCall(v[0], v[1])),
                    Long.toHexString(v[0]) + " " + Long.toHexString(v[1]));
        }
        long salt = 0xA770DE9107L;
        for (long i = 0; i < 64; i++) {
            long key = i * 0x9E3779B97F4A7C15L;
            assertEquals(reference(salt, key), eval(module, bucketCall(salt, key)));
        }
        System.out.println("ATTO_STDLIB_DEPLOY_ROUTE_JAVA_GUEST_PASS vectors=" + vectors.size() + " extra=64");
    }

    @Test
    void failClosedEdgesExecuteAsGuest() throws IOException {
        String module = resource("deploy_route.atto");
        assertEquals(-1, eval(module, "deploy_bucket_v1(-1, 0, 0, 0)"));
        assertEquals(-1, eval(module, "deploy_bucket_v1(0, 0, 4294967296, 0)"));
        assertEquals(1, eval(module, "deploy_routes_to_candidate(99, 100) ? 1 : 0"));
        assertEquals(0, eval(module, "deploy_routes_to_candidate(100, 100) ? 1 : 0"));
        assertEquals(0, eval(module, "deploy_routes_to_candidate(5, 10001) ? 1 : 0"));
        assertEquals(2, eval(module, "deploy_generation_next(1)"));
        assertEquals(-1, eval(module, "deploy_generation_next(0)"));
        assertEquals(-1, eval(module, "deploy_generation_next(9223372036854775806)"));
        assertEquals(1, eval(module, "deploy_epoch_accepts(3, 3) ? 1 : 0"));
        assertEquals(0, eval(module, "deploy_epoch_accepts(0, 0) ? 1 : 0"));
        assertEquals(1, eval(module, "deploy_code_abi_compatible(1, 7, 8, 9, 0, 1, 7, 8, 9, 0) ? 1 : 0"));
        assertEquals(0, eval(module, "deploy_code_abi_compatible(1, 7, 8, 9, 0, 1, 7, 8, 10, 0) ? 1 : 0"));
    }
}
