package dev.oreslang.compiler;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

/** Standalone byte-contract test, not a resolver or cache admission proof. */
public final class IncrementalDeclarationIdDifferentialSelfTest {
    private static final byte[] DOMAIN = "atto.incremental.decl-id.v1\0".getBytes(StandardCharsets.US_ASCII);

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void field(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static void sequence(DataOutputStream out, List<String> values) throws IOException {
        out.writeInt(values.size());
        for (String value : values) field(out, value);
    }

    private static byte[] oracle(IncrementalDeclarationId id) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.write(DOMAIN);
            field(out, id.packageInstance());
            out.writeByte(id.scopeKind().equals("file") ? 'F' : 'N');
            field(out, id.scope());
            sequence(out, id.enclosing());
            field(out, id.kind());
            field(out, id.name());
            sequence(out, id.overload());
        }
        return bytes.toByteArray();
    }

    private static String field(DataInputStream in) throws IOException {
        int size = in.readInt();
        require(size > 0 && size <= 4096, "field bound");
        byte[] bytes = in.readNBytes(size);
        require(bytes.length == size, "truncated field");
        String value = new String(bytes, StandardCharsets.UTF_8);
        require(Arrays.equals(bytes, value.getBytes(StandardCharsets.UTF_8)), "invalid UTF-8");
        return value;
    }

    private static List<String> sequence(DataInputStream in) throws IOException {
        int count = in.readInt();
        require(count >= 0 && count <= 128, "sequence bound");
        var values = new java.util.ArrayList<String>(count);
        for (int i = 0; i < count; i++) values.add(field(in));
        return List.copyOf(values);
    }

    private static IncrementalDeclarationId decode(byte[] bytes) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            require(Arrays.equals(DOMAIN, in.readNBytes(DOMAIN.length)), "domain");
            String pkg = field(in);
            int tag = in.readUnsignedByte();
            require(tag == 'F' || tag == 'N', "scope tag");
            var result = new IncrementalDeclarationId(pkg, tag == 'F' ? "file" : "namespace",
                    field(in), sequence(in), field(in), field(in), sequence(in));
            require(in.read() == -1, "trailing data");
            return result;
        }
    }

    private static void rejects(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid identity admitted");
    }

    private static IncrementalDeclarationId withName(String name) {
        return new IncrementalDeclarationId("pkg", "namespace", "net.http", List.of(),
                "function", name, List.of());
    }

    public static void main(String[] args) throws IOException {
        var seen = new HashSet<String>();
        int cases = 0;
        List<List<String>> sequences = List.of(List.of(), List.of("ab", "c"), List.of("a", "bc"),
                List.of("x:y", "z"), List.of("x", "y:z"), List.of("é"), List.of("e\u0301"));
        for (String pkg : List.of("pkg:a", "pkg:b", "é", "e\u0301")) {
            for (String scopeKind : List.of("namespace", "file")) {
                String scope = scopeKind.equals("file") ? "net/http.atto" : "net.http";
                for (String kind : List.of("function", "method", "constructor", "type", "field", "actor", "constant")) {
                    for (String name : List.of("a", "ab", "x:y", "é", "e\u0301", "\ud83d\ude00")) {
                        for (List<String> enclosing : sequences) {
                            for (List<String> overload : sequences) {
                                var id = new IncrementalDeclarationId(pkg, scopeKind, scope, enclosing, kind, name, overload);
                                byte[] actual = id.canonical();
                                require(Arrays.equals(actual, oracle(id)), "independent encoding");
                                require(id.equals(decode(actual)), "round trip");
                                require(seen.add(HexFormat.of().formatHex(actual)), "canonical collision");
                                cases++;
                            }
                        }
                    }
                }
            }
        }
        require(cases == 16464, "inventory");
        require(decode(withName("é".repeat(256)).canonical()).name().equals("é".repeat(256)), "512-byte name");
        rejects(() -> withName("é".repeat(257)).canonical());
        require(decode(withName("a".repeat(512)).canonical()).name().length() == 512, "512 ASCII bytes");
        rejects(() -> withName("a".repeat(513)).canonical());
        rejects(() -> withName("x\0y").canonical());
        rejects(() -> withName("x\u007fy").canonical());
        rejects(() -> withName("\ud800").canonical());
        var base = withName("a");
        // Derive the exact total byte boundary independently from the format.
        int baseBytes = oracle(base).length;
        var overload = new java.util.ArrayList<String>();
        int remaining = 65536 - baseBytes;
        while (remaining > 4100) { overload.add("x".repeat(4096)); remaining -= 4100; }
        require(remaining > 4, "final boundary field");
        overload.add("x".repeat(remaining - 4));
        var exact = new IncrementalDeclarationId(base.packageInstance(), base.scopeKind(), base.scope(),
                base.enclosing(), base.kind(), base.name(), overload);
        require(exact.canonical().length == 65536, "total byte boundary");
        require(exact.equals(decode(exact.canonical())), "boundary round trip");
        overload.set(overload.size() - 1, overload.getLast() + "x");
        rejects(() -> new IncrementalDeclarationId(base.packageInstance(), base.scopeKind(), base.scope(),
                base.enclosing(), base.kind(), base.name(), overload).canonical());
        System.out.println("DECL_ID_DIFFERENTIAL_PASS cases=" + cases + " boundary_rejections=6");
    }
}
