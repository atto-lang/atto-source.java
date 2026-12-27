import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Host reference witness, not compiler integration or receipt attestation. */
public final class CheckedStringObligationWitness {
    private static final List<String> FIELDS = List.of("literal", "payload", "schema", "options", "provider", "engine", "engine_version", "policy", "level");
    private static final List<String> LEVELS = List.of("parse", "prepare", "plan", "execute");
    static String key(Map<String,String> fields) throws Exception {
        if (fields.size() != FIELDS.size() || !fields.keySet().containsAll(FIELDS)) throw new IllegalArgumentException("fields");
        StringBuilder frame = new StringBuilder("atto.checked-string.obligation.v1\n");
        for (int i = 0; i < FIELDS.size(); i++) {
            String v = fields.get(FIELDS.get(i));
            if (v == null || (i < 8 ? !v.matches("[0-9a-f]{64}") : !LEVELS.contains(v))) throw new IllegalArgumentException("value");
            frame.append(v).append('\n');
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frame.toString().getBytes(StandardCharsets.US_ASCII)));
    }
    private static void reject(Map<String,String> value) throws Exception {
        try { key(value); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("unexpected acceptance");
    }
    public static void main(String[] args) throws Exception {
        Map<String,String> base = new LinkedHashMap<>();
        for (int i = 0; i < 8; i++) base.put(FIELDS.get(i), Integer.toString(i).repeat(64));
        base.put("level", "prepare");
        if (!key(base).equals("11371b00f42d950faaf1c8a4546b166343a43aaf107be696950d68ff918a87bd")) throw new AssertionError("known answer");
        var keys = new HashSet<String>();
        for (int mask = 0; mask < 256; mask++) for (String level : LEVELS) {
            var value = new LinkedHashMap<>(base);
            value.put("level", level);
            for (int i = 0; i < 8; i++) if ((mask & (1 << i)) != 0) value.put(FIELDS.get(i), "f".repeat(64));
            String k = key(value);
            if (!keys.add(k) || !k.equals(key(value.reversed()))) throw new AssertionError("key or order");
        }
        for (String bad : new String[]{"A".repeat(64), "a".repeat(63), "a".repeat(64)+"\n", null}) {
            var value = new LinkedHashMap<>(base); value.put("payload", bad); reject(value);
        }
        var wrong = new LinkedHashMap<>(base); wrong.put("level", "unknown"); reject(wrong);
        wrong = new LinkedHashMap<>(base); wrong.put("extra", "1"); reject(wrong);
        wrong = new LinkedHashMap<>(base); wrong.remove("level"); reject(wrong);
        System.out.println(keys.size()+" keys, 1024 order checks, 7 negative controls, shared known answer passed");
    }
}
