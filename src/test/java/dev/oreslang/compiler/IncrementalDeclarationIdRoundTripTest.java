package dev.oreslang.compiler;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

/** Standalone exact-byte test; no compiler runtime or external dependencies. */
public final class IncrementalDeclarationIdRoundTripTest {
    private static final byte[] DOMAIN = "atto.incremental.decl-id.v1\0".getBytes(StandardCharsets.US_ASCII);
    private static void require(boolean value) {
        if (!value) throw new AssertionError("declaration identity round-trip mismatch");
    }
    private static String field(DataInputStream in) throws IOException {
        int count = in.readInt();
        require(count > 0 && count <= 4096);
        byte[] bytes = in.readNBytes(count);
        require(bytes.length == count);
        String text = new String(bytes, StandardCharsets.UTF_8);
        require(Arrays.equals(bytes, text.getBytes(StandardCharsets.UTF_8)));
        return text;
    }
    private static List<String> sequence(DataInputStream in) throws IOException {
        int count = in.readInt();
        require(count >= 0 && count <= 128);
        var values = new ArrayList<String>();
        for (int i = 0; i < count; i++) values.add(field(in));
        return values;
    }
    private static IncrementalDeclarationId decode(byte[] encoded) throws IOException {
        require(encoded.length <= 65536);
        try (var in = new DataInputStream(new ByteArrayInputStream(encoded))) {
            require(Arrays.equals(DOMAIN, in.readNBytes(DOMAIN.length)));
            String pkg = field(in);
            int tag = in.readUnsignedByte();
            require(tag == 'N' || tag == 'F');
            var result = new IncrementalDeclarationId(pkg, tag == 'N' ? "namespace" : "file",
                    field(in), sequence(in), field(in), field(in), sequence(in));
            require(in.read() == -1);
            return result;
        }
    }
    private static void rejects(IncrementalDeclarationId id) {
        try { id.canonical(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid identity accepted");
    }
    public static void main(String[] args) throws Exception {
        var hex = HexFormat.of();
        var seen = new HashSet<String>();
        var digest = MessageDigest.getInstance("SHA-256");
        var packages = List.of("workspace:shop", "p_"+"a".repeat(64), "p_"+"b".repeat(64));
        var scopes = List.of(List.of("namespace","a"), List.of("namespace","a.b"),
                List.of("file","a.atto"), List.of("file","a/b.atto"));
        var paths = List.of(List.<String>of(), List.of("a"), List.of("a","bc"), List.of("ab","c"));
        var kinds = List.of("function","method","constructor","type","field","actor","constant");
        var names = List.of("f","ab","a:b","é","e\u0301","𐐀");
        var overloads = List.of(List.<String>of(), List.of("int"), List.of("x","yz"), List.of("xy","z"));
        for (String pkg : packages) for (var scope : scopes) for (var path : paths)
            for (String kind : kinds) for (String name : names) for (var overload : overloads) {
                var id = new IncrementalDeclarationId(pkg,scope.get(0),scope.get(1),path,kind,name,overload);
                byte[] bytes = id.canonical();
                require(id.equals(decode(bytes)));
                require(seen.add(hex.formatHex(bytes)));
                digest.update(bytes);
            }
        require(seen.size() == 8064);
        String corpus = hex.formatHex(digest.digest());
        require(corpus.equals("e737befd36c8ef8cea22aea08ec86b5a6c3818729a3e426c833a2342e021b92f"));
        System.out.println("DECL_ID_CORPUS cases="+seen.size()+" sha256="+corpus);
        // Exact UTF-8 byte boundary, not UTF-16 length or Unicode scalar count.
        for (String s : List.of("x".repeat(512),"é".repeat(256),"𐐀".repeat(128))) {
            var id = new IncrementalDeclarationId("p","namespace","a",List.of(),"function",s,List.of());
            require(id.equals(decode(id.canonical())));
            rejects(new IncrementalDeclarationId("p","namespace","a",List.of(),"function",s+"x",List.of()));
        }
        var base = new IncrementalDeclarationId("p","namespace","a",List.of(),"function","f",List.of());
        int remaining = 65536 - base.canonical().length - 16*4;
        var fields = new ArrayList<String>();
        for (int i = 0; i < 15; i++) { fields.add("x".repeat(4096)); remaining -= 4096; }
        require(remaining > 0 && remaining < 4096);
        fields.add("x".repeat(remaining));
        var exact = new IncrementalDeclarationId("p","namespace","a",List.of(),"function","f",fields);
        require(exact.canonical().length == 65536 && exact.equals(decode(exact.canonical())));
        fields.set(15, fields.get(15)+"x");
        rejects(new IncrementalDeclarationId("p","namespace","a",List.of(),"function","f",fields));
        require(exact.canonical().length == 65536);
        System.out.println("DECL_ID_BOUNDARIES positive=4 negative=4 snapshot=1");
    }
}
