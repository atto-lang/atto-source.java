package dev.oreslang.runtime;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TenantGrantTest {
    static TenantExecutionLease.Binding binding() {
        return new TenantExecutionLease.Binding("tenant", "domain", 1, 2,
                "a".repeat(64), "b".repeat(64), 3, "shared_process");
    }

    static KeyPair key() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    static byte[] sign(KeyPair key, byte[] challenge) throws Exception {
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(challenge);
        return signer.sign();
    }

    private static TenantGrant request(KeyPair key) {
        return new TenantGrant(key.getPublic(), binding(), TimeUnit.SECONDS.toNanos(30));
    }

    @Test void validOnceAndRevocable() throws Exception {
        var key = key();
        var grant = request(key);
        var signature = sign(key, grant.challenge());
        var lease = grant.verify(signature);
        lease.claim();
        lease.requireCurrent();
        assertThrows(SecurityException.class, () -> grant.verify(signature));
        assertThrows(SecurityException.class, () -> request(key).verify(signature));
        grant.revoke();
        assertThrows(SecurityException.class, lease::requireCurrent);
    }

    @Test void substitutedKeyOrModifiedChallengeIsDenied() throws Exception {
        var key = key();
        var grant = request(key);
        var altered = grant.challenge();
        altered[altered.length - 1] ^= 1;
        assertThrows(SecurityException.class, () -> grant.verify(sign(key, altered)));
        assertThrows(SecurityException.class, () -> grant.verify(sign(key, grant.challenge())));
        var another = request(key);
        assertThrows(SecurityException.class, () -> another.verify(sign(key(), another.challenge())));
    }

    @Test void invalidationBeforeResponseAndExpiredGrant() throws Exception {
        var key = key();
        var grant = request(key);
        grant.revoke();
        assertThrows(SecurityException.class, () -> grant.verify(sign(key, grant.challenge())).claim());
        var expired = new TenantGrant(key.getPublic(), binding(), 1);
        assertThrows(SecurityException.class, () -> expired.verify(sign(key, expired.challenge())).claim());
    }
}
