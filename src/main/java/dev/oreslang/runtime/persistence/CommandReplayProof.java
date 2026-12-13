package dev.oreslang.runtime.persistence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/** Host digest format shared with the conformance reference; not a MAC. */
final class CommandReplayProof {
    private CommandReplayProof() {}
    static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    static String eventsDigest(int schema, List<byte[]> events) {
        if (schema < 1 || events.isEmpty() || events.size() > 256) throw new IllegalArgumentException("invalid batch");
        StringBuilder s = new StringBuilder("[").append(schema).append(",[");
        long size = 0;
        for (int i=0; i<events.size(); i++) {
            byte[] e = events.get(i);
            size += e.length;
            if (size > 1048576) throw new IllegalArgumentException("batch too large");
            if (i>0) s.append(',');
            s.append('"').append(Base64.getEncoder().encodeToString(e)).append('"');
        }
        return sha256(s.append("]]").toString().getBytes(StandardCharsets.UTF_8));
    }
    static boolean valid(String s) { return s != null && s.matches("[0-9a-f]{64}"); }
}
