package dev.oreslang.compiler;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

/** Standalone finite host metadata parity census; not compiler guest qualification. */
public final class DeclarationIdentityCensus {
    private static void check(boolean value) {
        if (!value) throw new AssertionError("identity census mismatch");
    }
    public static void main(String[] args) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        var seen = new HashSet<String>();
        List<List<String>> paths = List.of(List.of(), List.of("a"), List.of("a", "bc"), List.of("ab", "c"));
        List<List<String>> overloads = List.of(List.of(), List.of("int"), List.of("x", "yz"), List.of("xy", "z"));
        long bytes = 0;
        for (String pkg : List.of("workspace:shop", "p_" + "a".repeat(64), "p_" + "b".repeat(64)))
        for (List<String> scope : List.of(List.of("namespace", "a"), List.of("namespace", "a.b"), List.of("file", "a.atto"), List.of("file", "a/b.atto")))
        for (List<String> enclosing : paths)
        for (String kind : List.of("function", "method", "constructor", "type", "field", "actor", "constant"))
        for (String name : List.of("f", "ab", "a:b", "é", "e\u0301"))
        for (List<String> overload : overloads) {
            byte[] encoded = new IncrementalDeclarationId(pkg, scope.get(0), scope.get(1), enclosing, kind, name, overload).canonical();
            check(seen.add(HexFormat.of().formatHex(encoded)));
            digest.update(ByteBuffer.allocate(4).putInt(encoded.length).array());
            digest.update(encoded);
            bytes += 4L + encoded.length;
        }
        String hash = HexFormat.of().formatHex(digest.digest());
        check(seen.size() == 6720);
        check(hash.equals("1ef719c495e56107c7d0179c7b9cb530d566a7feca1d4ac1850cb227addf19ff"));
        System.out.println("vectors=" + seen.size() + " bytes=" + bytes + " sha256=" + hash);
    }
}
