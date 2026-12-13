package dev.oreslang.compiler;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class NamespaceArtifactIdentityDifferentialTest {
    private static void field(DataOutputStream out, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }
    private static String reference(NamespaceArtifactIdentity.Key key, Map<String,String> members) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            field(out, "atto.java.namespace-interface.v2");
            field(out, key.packageId());
            out.writeBoolean(key.namespace() != null);
            if (key.namespace() != null) field(out, key.namespace());
            out.writeInt(members.size());
            var sorted = new ArrayList<>(members.keySet());
            sorted.sort(Comparator.naturalOrder());
            for (String id : sorted) {
                field(out,id);
                out.write(HexFormat.of().parseHex(members.get(id)));
            }
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
    }

    @Test void structuredKeysAndCanonicalDigestDifferential() throws Exception {
        String[] names = {"a","b","#","%","%23","a#b","a%b","é","e\u0301","𐐀"};
        var labels = new HashSet<String>();
        var hashes = new HashSet<String>();
        int comparisons = 0;
        for (String pkg : names) {
            var namespaces = new ArrayList<>(Arrays.asList(names));
            namespaces.add(null);
            for (String ns : namespaces) {
                var key = new NamespaceArtifactIdentity.Key(pkg, ns);
                assertTrue(labels.add(key.displayKey()));
                for (String left : names) for (String right : names) {
                    if (left.equals(right)) continue;
                    var members = new LinkedHashMap<String,String>();
                    members.put(left, "00".repeat(32));
                    members.put(right, "ff".repeat(32));
                    String expected = reference(key,members);
                    String actual = NamespaceArtifactIdentity.namespaceInterface(key,members);
                    assertEquals(expected,actual);
                    assertTrue(hashes.add(actual));
                    var reversed = new LinkedHashMap<String,String>();
                    reversed.put(right,members.get(right));
                    reversed.put(left,members.get(left));
                    assertEquals(actual,NamespaceArtifactIdentity.namespaceInterface(key,reversed));
                    comparisons++;
                }
            }
        }
        assertEquals(110,labels.size());
        assertEquals(9900,comparisons);
        assertEquals("a#b"+"#"+"a","a"+"#"+"b#a");
        assertNotEquals(new NamespaceArtifactIdentity.Key("a#b","a").displayKey(),
            new NamespaceArtifactIdentity.Key("a","b#a").displayKey());
        System.out.println("JAVA_NAMESPACE_DIFFERENTIAL keys="+labels.size()+" frames="+comparisons+" reorder_checks="+comparisons);
    }
}
