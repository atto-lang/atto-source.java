package dev.oreslang.runtime;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Single-use host challenge for an external broker. The pinned key, binding
 * and maximum lifetime come from trusted host configuration and qualification.
 * This is a grant protocol distinct from the stored policy signature.
 */
final class TenantGrant {
    private final PublicKey pinned;
    private final byte[] request;
    private final TenantExecutionLease lease;
    private final AtomicBoolean consumed = new AtomicBoolean();

    TenantGrant(PublicKey pinned, TenantExecutionLease.Binding expected, long lifetimeNanos) {
        this.pinned = Objects.requireNonNull(pinned);
        // Charge transport and verification time against the requested budget.
        lease = new TenantExecutionLease(expected, new AtomicReference<>(expected), lifetimeNanos);
        byte[] nonce = new byte[32];
        new SecureRandom().nextBytes(nonce);
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeBytes("atto.tenant-execution-grant.v1\0");
            out.write(nonce);
            field(out, expected.tenant());
            field(out, expected.domain());
            out.writeLong(expected.incarnation());
            out.writeLong(expected.revision());
            field(out, expected.policyDigest());
            field(out, expected.artifactDigest());
            out.writeLong(expected.hardwareEpoch());
            field(out, expected.topology());
            out.writeLong(lifetimeNanos);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        request = bytes.toByteArray();
    }

    private static void field(DataOutputStream out, String value) throws IOException {
        var utf8 = java.nio.charset.StandardCharsets.UTF_8;
        if (value.length() > 1024 || !utf8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("invalid grant field");
        }
        byte[] encoded = value.getBytes(utf8);
        out.writeInt(encoded.length);
        out.write(encoded);
    }

    // Broker must independently authorize every field before signing these bytes.
    byte[] challenge() { return request.clone(); }

    TenantExecutionLease verify(byte[] signature) {
        if (!consumed.compareAndSet(false, true)) throw new SecurityException("grant already consumed");
        try {
            if (signature == null || signature.length != 64) throw new SecurityException("missing grant");
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(pinned);
            verifier.update(request);
            if (!verifier.verify(signature.clone())) throw new SecurityException("invalid grant");
            // ActorRuntime.forTenant claims the lease and rechecks expiry/revocation.
            return lease;
        } catch (GeneralSecurityException e) {
            throw new SecurityException("grant verification failed", e);
        }
    }

    void revoke() { lease.revoke(); }
}
