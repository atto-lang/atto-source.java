package dev.oreslang.runtime.deploy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Java host port of the portable hot-deploy routing core,
 * atto-common-source {@code stdlib/core/deploy_route.atto}
 * (contract {@code contracts/v1/hot-deploy}, atto-spec
 * {@code architecture/actor-deployment-api-v1.md}).
 *
 * <p>Every function decides exactly what the shared {@code .atto} module
 * decides; {@code bucket-vectors-v1.txt} is normative and vendored under
 * {@code src/test/resources/atto-hot-deploy-v1}. 64-bit values are Java
 * {@code long}s read as unsigned, where the {@code .atto} source carries them
 * as two 32-bit halves.</p>
 */
public final class AttoDeployRouteV1 {
    private AttoDeployRouteV1() { }

    /** Shared deployment ABI status codes (contract README; LLVM AttoActorDeployV1.h). */
    public static final int OK = 0;
    public static final int INVALID_ARTIFACT = 1;
    public static final int INCOMPATIBLE = 2;
    public static final int STALE_EPOCH = 3;
    public static final int BUSY = 4;
    public static final int NO_CANDIDATE = 5;
    public static final int BAD_MEMBER = 6;
    public static final int INVALID_ARGUMENT = 7;
    public static final int RESOURCE_LIMIT = 8;
    /** Schema-changing candidate has no reverse migrator (v1): promote-all or abort-before-routing. */
    public static final int ROLLBACK_UNAVAILABLE = 9;
    /** The member may not take new work: stopped, or on a fenced or failed candidate. */
    public static final int NO_ELIGIBLE_ROUTE = 10;
    /** The operation ID already belongs to a different request. */
    public static final int OPERATION_CONFLICT = 11;
    /** The operation ID was used up and its receipt is gone; it will not run. */
    public static final int RECEIPT_EXPIRED = 12;
    /** No record of the operation here, e.g. its ID predates a restart. Inspect before resending. */
    public static final int OUTCOME_UNKNOWN = 13;

    public static final int BUCKETS = 10_000;

    /** Last generation {@link #generationNext} may still advance (exclusive bound in the .atto source). */
    static final long GENERATION_LIMIT = 9_223_372_036_854_775_806L;

    static long splitmix64(long x) {
        long z = x + 0x9e3779b97f4a7c15L;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** {@code deploy_bucket_v1}: splitmix64(key XOR salt) mod 10000, both unsigned 64-bit. */
    public static int bucket(long salt, long key) {
        return (int) Long.remainderUnsigned(splitmix64(key ^ salt), BUCKETS);
    }

    /**
     * The key of a text: the first 8 bytes of the SHA-256 of its UTF-8 bytes, most
     * significant first. An {@code int} is its own key.
     */
    public static long textKey(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest).getLong();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** {@code deploy_bps_valid}. */
    public static boolean bpsValid(long bps) {
        return bps >= 0 && bps <= BUCKETS;
    }

    /** {@code deploy_routes_to_candidate}: out-of-range inputs never route to the candidate. */
    public static boolean routesToCandidate(long bucket, long bps) {
        return bucket >= 0 && bucket < BUCKETS && bps >= 0 && bps <= BUCKETS && bucket < bps;
    }

    /** {@code deploy_generation_next}: next generation, or -1 when exhausted or invalid. Never wraps. */
    public static long generationNext(long generation) {
        if (generation < 1 || generation >= GENERATION_LIMIT) return -1;
        return generation + 1;
    }

    /** {@code deploy_epoch_accepts}: compare-and-swap admission. */
    public static boolean epochAccepts(long expected, long current) {
        return expected >= 1 && expected == current;
    }

    /**
     * {@code deploy_code_abi_compatible}: a code-only (same-heap) swap requires
     * identical field count, state schema, DATA protocol and nonzero parent
     * CONTROL contract identities, and neither image may use the suspending
     * profile (flags 0).
     */
    public static boolean codeAbiCompatible(long fieldsA, long schemaA, long protocolA, long controlA, long flagsA,
                                            long fieldsB, long schemaB, long protocolB, long controlB, long flagsB) {
        return fieldsA >= 1 && fieldsA == fieldsB
                && schemaA == schemaB && protocolA == protocolB
                && controlA != 0 && controlA == controlB
                && flagsA == 0 && flagsB == 0;
    }
}
