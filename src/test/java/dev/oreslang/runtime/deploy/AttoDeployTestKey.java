package dev.oreslang.runtime.deploy;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.HexFormat;

/** A new key that signs images for one cohort. It lives as long as the test. */
public final class AttoDeployTestKey {
    private final String cohort;
    private final KeyPair pair;

    public AttoDeployTestKey(String cohort) throws GeneralSecurityException {
        this.cohort = cohort;
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        pair = generator.generateKeyPair();
    }

    /** Its line in a file of trusted keys. */
    public String line(String name) {
        var point = ((ECPublicKey) pair.getPublic()).getW();
        return "p256 04" + hex(point.getAffineX()) + hex(point.getAffineY()) + " " + name;
    }

    private static String hex(BigInteger number) { return String.format("%064x", number); }

    public String sign(String sha256) { return sign(sha256, cohort); }

    public String sign(String sha256, String cohort) {
        try {
            Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
            signature.initSign(pair.getPrivate());
            signature.update(("atto-actor-image/1\nsha256\t" + sha256 + "\ncohort\t" + cohort + "\n").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(signature.sign());
        } catch (GeneralSecurityException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** The private key as a file for {@code atto-deploy --sign-with}. */
    public Path pem(Path file) throws IOException {
        return write(file, "rw-------", "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
    }

    public static Path trust(Path file, String... lines) throws IOException { return write(file, "rw-r--r--", String.join("\n", lines)); }

    static Path write(Path file, String access, String text) throws IOException {
        Files.writeString(file, text);
        return Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(access));
    }
}
