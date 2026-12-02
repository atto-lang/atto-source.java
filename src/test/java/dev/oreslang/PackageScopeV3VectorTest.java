package dev.oreslang;

import dev.oreslang.compiler.PackageLayout;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

final class PackageScopeV3VectorTest {
    private record Row(String pkg, String kind, String key, PackageLayout.ScopeKey actual) {}
    private static String header(String mode) {
        return switch (mode) {
            case "OMIT" -> null;
            case "FILE" -> Parser.FILE_NAMESPACE_MARKER;
            case "FOLDER" -> Parser.FOLDER_NAMESPACE_MARKER;
            case "ROOT" -> Parser.ROOT_NAMESPACE_MARKER;
            case "NET" -> "net";
            case "SHOP" -> "shop_app";
            case "D1" -> Parser.DERIVED_NAMESPACE_PREFIX + "1";
            case "D2" -> Parser.DERIVED_NAMESPACE_PREFIX + "2";
            default -> throw new AssertionError(mode);
        };
    }
    @Test void portableScopeVectorsAndEquivalenceRelation() throws Exception {
        var layout = new PackageLayout(Map.of("app", "shop_app",
                "app/vendor/json", "json", "app2", "other"));
        var lines = Files.readAllLines(Path.of("formal/package-scope-v3-vectors.tsv"));
        assertEquals("unit\tpackage_id\tmode\tkind\tkey", lines.getFirst());
        List<Row> accepted = new ArrayList<>();
        int rejected = 0;
        for (String line : lines.subList(1, lines.size())) {
            String[] v = line.split("\t", -1);
            assertEquals(5, v.length, line);
            String unit = v[0], pkg = v[1], mode = v[2], kind = v[3], key = v[4];
            assertEquals(pkg, layout.packageId(unit), line);
            if (kind.equals("REJECT")) {
                assertThrows(IllegalArgumentException.class, () -> layout.scopeOf(unit, header(mode)), line);
                rejected++;
                continue;
            }
            var scope = layout.scopeOf(unit, header(mode));
            assertEquals(pkg, scope.packageId(), line);
            assertEquals(kind, scope.kind().name(), line);
            assertEquals(key, scope.key(), line);
            assertEquals(!kind.equals("FILE"), scope.shared(), line);
            assertEquals(kind.equals("NAMED") ? key : null, layout.effectiveNamespace(unit, header(mode)), line);
            accepted.add(new Row(pkg, kind, key, scope));
        }
        assertEquals(68, accepted.size());
        assertEquals(8, rejected);
        int same = 0, different = 0;
        for (Row a : accepted) for (Row b : accepted) {
            boolean expected = a.pkg().equals(b.pkg()) && a.kind().equals(b.kind()) && a.key().equals(b.key());
            assertEquals(expected, a.actual().equals(b.actual()), a + " / " + b);
            assertEquals(expected, a.actual().qualified().equals(b.actual().qualified()), a + " / " + b);
            if (expected) { assertEquals(a.actual().hashCode(), b.actual().hashCode()); same++; }
            else different++;
        }
        assertEquals(256, same);
        assertEquals(4368, different);
        System.out.println("PACKAGE_SCOPE_V3_MATRIX_PASS rows=76 pairs=4624");
    }

    @Test void pinnedPackageInstancesDoNotCollapse() {
        String first = "p_" + "a".repeat(64), second = "p_" + "b".repeat(64);
        var layout = PackageLayout.pinned(Map.of("x/a.atto", first, "x/b.atto", first, "y/a.atto", second));
        assertEquals(layout.scopeOf("x/a.atto", "net"), layout.scopeOf("x/b.atto", "net"));
        assertNotEquals(layout.scopeOf("x/a.atto", "net"), layout.scopeOf("y/a.atto", "net"));
        assertNotEquals(layout.scopeOf("x/a.atto", null), layout.scopeOf("x/b.atto", null));
        assertEquals(layout.scopeOf("x/a.atto", null), layout.scopeOf("x/a.atto", Parser.FILE_NAMESPACE_MARKER));
        assertThrows(IllegalArgumentException.class, () -> layout.scopeOf("x/a.atto", Parser.FOLDER_NAMESPACE_MARKER));
        assertThrows(IllegalArgumentException.class, () -> layout.scopeOf("x/a.atto", Parser.ROOT_NAMESPACE_MARKER));
        assertThrows(IllegalArgumentException.class, () -> layout.scopeOf("x/a.atto", Parser.DERIVED_NAMESPACE_PREFIX + "1"));
        assertThrows(IllegalArgumentException.class, () -> new PackageLayout(Map.of("x", "same", "y", "same")));
    }
}
