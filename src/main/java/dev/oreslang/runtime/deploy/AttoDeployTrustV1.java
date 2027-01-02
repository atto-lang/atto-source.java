package dev.oreslang.runtime.deploy;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Who may put an image into this process: the signed images of atto-common-source
 * contracts/v1/hot-deploy/README.md. ECDSA on P-256 with SHA-256.
 */
final class AttoDeployTrustV1 {
    static final int MAXIMUM_KEYS = 16;
    private static final int MAXIMUM_FILE = 65535;
    private static final String START = "p256 04";
    /** y^2 = x^3 - 3x + B modulo P. */
    private static final BigInteger P = new BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16),
            B = new BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16);

    private final List<PublicKey> keys;

    private AttoDeployTrustV1(List<PublicKey> keys) { this.keys = keys; }

    int size() { return keys.size(); }

    /**
     * Reads a file with one {@code p256 KEY NAME} in each line.
     *
     * @throws IOException if it cannot be used. The program must not go on without the check
     */
    static AttoDeployTrustV1 read(Path path) throws IOException {
        // A pipe would make the open wait.
        if (!Files.isRegularFile(path)) throw unusable(path, " is not a file", null);
        Set<PosixFilePermission> access = Files.getPosixFilePermissions(path);
        if (access.contains(PosixFilePermission.GROUP_WRITE) || access.contains(PosixFilePermission.OTHERS_WRITE))
            throw unusable(path, " can be written by its group or others", null);
        byte[] bytes;
        try (var in = Files.newInputStream(path)) {
            bytes = in.readNBytes(MAXIMUM_FILE + 1);
        } catch (IOException unreadable) {
            throw unusable(path, " cannot be read", unreadable);
        }
        if (bytes.length > MAXIMUM_FILE) throw unusable(path, " is too large", null);
        List<PublicKey> keys = new ArrayList<>();
        String[] lines = new String(bytes, StandardCharsets.ISO_8859_1).split("\n", -1);
        for (int at = 0; at < lines.length; at++) {
            if (lines[at].isEmpty() || lines[at].startsWith("#")) continue;
            PublicKey key = key(lines[at]);
            if (key == null) throw unusable(path, ", line " + (at + 1) + " is not one", null);
            if (keys.size() == MAXIMUM_KEYS) throw unusable(path, ", line " + (at + 1) + " is one too many", null);
            keys.add(key);
        }
        if (keys.isEmpty()) throw unusable(path, " has no key", null);
        return new AttoDeployTrustV1(List.copyOf(keys));
    }

    private static IOException unusable(Path path, String why, Throwable cause) {
        return new IOException("the file with the trusted deploy keys needs 1 to " + MAXIMUM_KEYS + " lines \"p256 KEY NAME\": " + path + why, cause);
    }

    /** Null if the line is not a key. */
    private static PublicKey key(String line) {
        int middle = START.length() + 64, name = START.length() + 128 + 1;
        if (line.length() <= name || !line.startsWith(START) || line.charAt(name - 1) != ' '
                || line.substring(name).chars().anyMatch(letter -> letter < ' ' || letter == 127)) return null;
        String first = line.substring(START.length(), middle), second = line.substring(middle, name - 1);
        if (!first.matches("[0-9a-f]{64}") || !second.matches("[0-9a-f]{64}")) return null;
        BigInteger x = new BigInteger(first, 16), y = new BigInteger(second, 16);
        // KeyFactory does not check this.
        if (x.compareTo(P) >= 0 || y.compareTo(P) >= 0
                || y.pow(2).subtract(x.pow(3)).add(x.multiply(BigInteger.valueOf(3))).subtract(B).mod(P).signum() != 0) return null;
        try {
            AlgorithmParameters curve = AlgorithmParameters.getInstance("EC");
            curve.init(new ECGenParameterSpec("secp256r1"));
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), curve.getParameterSpec(ECParameterSpec.class)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("this Java runtime has no P-256", impossible);
        }
    }

    /**
     * Whether one of the keys signed this image for this cohort. A signature is
     * 128 lower-case hex digits; anything else is not one.
     */
    boolean signed(String cohort, String sha256, String signature) {
        if (!signature.matches("[0-9a-f]{128}")) return false;
        byte[] text = ("atto-actor-image/1\nsha256\t" + sha256 + "\ncohort\t" + cohort + "\n").getBytes(StandardCharsets.UTF_8),
                bytes = HexFormat.of().parseHex(signature);
        for (PublicKey key : keys) {
            try {
                Signature check = Signature.getInstance("SHA256withECDSAinP1363Format");
                check.initVerify(key);
                check.update(text);
                if (check.verify(bytes)) return true;
            } catch (SignatureException invalid) {
                // Java says this of a number out of range.
            } catch (GeneralSecurityException impossible) {
                throw new IllegalStateException("this Java runtime cannot check a P-256 signature", impossible);
            }
        }
        return false;
    }
}
