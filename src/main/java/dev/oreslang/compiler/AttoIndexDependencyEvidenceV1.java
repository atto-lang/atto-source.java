package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.TreeSet;
import java.util.StringJoiner;

/** Host-only projection of declared index facts, not a dependency manifest. */
final class AttoIndexDependencyEvidenceV1 {
    private record Edge(String owner, String target) {}
    private final TreeSet<String> declarations = new TreeSet<>();
    private final TreeSet<Edge> calls = new TreeSet<>(Comparator.comparing(Edge::owner).thenComparing(Edge::target));
    private boolean unsupported;
    void unsupported() { unsupported = true; }
    void declare(String key, boolean full) {
        if (!full || key == null || !key.matches("[A-Za-z_][A-Za-z0-9_]{0,127}/(?:0|[1-9][0-9]{0,9})")
                || declarations.size() >= 4096 || !declarations.add(key)) unsupported();
    }
    void call(String owner, String target, boolean exactLocal) {
        if (!exactLocal || owner == null || target == null || unsupported) { unsupported(); return; }
        calls.add(new Edge(owner,target));
        if (calls.size() > 200000) unsupported();
    }
    String bundle(String unit, String source, String facts) {
        if (unsupported || declarations.isEmpty()
                || calls.stream().anyMatch(e -> !declarations.contains(e.owner()) || !declarations.contains(e.target())))
            throw new IllegalArgumentException("E_INDEX_DEPENDENCY_EVIDENCE: unsupported declared direct-call profile");
        byte[] sourceBytes = bytes(source), factBytes = bytes(facts);
        if (sourceBytes.length > 16*1024*1024 || factBytes.length > 16*1024*1024)
            throw new IllegalArgumentException("dependency evidence byte budget exceeded");
        bytes(unit);
        var ids = new StringJoiner(",", "[", "]");
        for (String id : declarations) ids.add(quote(id));
        var edges = new StringJoiner(",", "[", "]");
        for (Edge edge : calls) edges.add("["+quote(edge.owner())+","+quote(edge.target())+"]");
        String output = "{\"schema\":\"atto-index-dependency-evidence-v1\",\"unit\":"+quote(unit)
            +",\"source_sha256\":"+quote(sha(sourceBytes))+",\"facts_sha256\":"+quote(sha(factBytes))
            +",\"facts_jsonl\":"+quote(facts)+",\"declarations\":"+ids+",\"direct_calls\":"+edges
            +",\"dependency_complete\":false}";
        if (bytes(output).length > 128*1024*1024) throw new IllegalArgumentException("bundle byte budget exceeded");
        return output;
    }
    private static byte[] bytes(String text) {
        if (text == null || text.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff))
            throw new IllegalArgumentException("invalid exact UTF-8 text");
        return text.getBytes(StandardCharsets.UTF_8);
    }
    private static String sha(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static String quote(String value) {
        var out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> { if (c < 0x20) out.append(String.format("\\u%04x", (int)c)); else out.append(c); }
            }
        }
        return out.append('"').toString();
    }
}
