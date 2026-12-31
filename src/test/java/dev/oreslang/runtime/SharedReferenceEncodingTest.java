package dev.oreslang.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Shared geometry only; no compiler lowering or allocation authority. */
final class SharedReferenceEncodingTest {
    @Test
    void scaledGeometryAndCapacity() throws Exception {
        List<String> lines = Files.readAllLines(Path.of("contracts/heap-reference-encoding-v1/cases.tsv"));
        assertEquals("encoding\tword\tregion_bytes\taccess_bytes\texpected\toffset_decimal", lines.get(0));
        var keys = new HashSet<String>();
        int scaled = 0, directOutsideProfile = 0, ok = 0, rejected = 0;
        for (String row : lines.subList(1, lines.size())) {
            String[] p = row.split("\t", -1);
            assertEquals(6, p.length, row);
            assertTrue(keys.add(String.join("\t", p[0], p[1], p[2], p[3])), row);
            if (p[0].equals("direct-byte-offset32")) { directOutsideProfile++; continue; }
            assertEquals("scaled8-plus1-ref32", p[0], row);
            long w = Long.parseLong(p[1]), region = Long.parseLong(p[2]), width = Long.parseLong(p[3]);
            assertTrue(p[4].equals("GEOMETRY_OK") || p[4].equals("REJECT"), row);
            long expected = p[4].equals("GEOMETRY_OK") ? Long.parseLong(p[5]) : -1;
            if (expected < 0) assertEquals("-", p[5], row);
            long actual = w < 0 || w > 0xffffffffL ? -1 :
                ActorSlabHeap.checkedRegionOffset((int) w, region, width);
            assertEquals(expected, actual, row);
            scaled++;
            if (actual >= 0) ok++; else rejected++;
        }
        assertEquals(2496, keys.size());
        assertEquals(1248, scaled);
        assertEquals(1248, directOutsideProfile);
        assertEquals(scaled, ok + rejected);
        // Encoding geometry accepts high words, actual direct-buffer capacity cannot.
        assertEquals(34359738352L, ActorSlabHeap.checkedRegionOffset(-1, 34359738360L, 8));
        assertThrows(IllegalArgumentException.class, () -> new ActorSlabHeap(1L << 31, 4096));
        System.out.printf("JAVA_SHARED_REFERENCE_ENCODING_PASS scaled=%d admitted=%d rejected=%d outside_direct_profile=%d%n",
                scaled, ok, rejected, directOutsideProfile);
    }
}
