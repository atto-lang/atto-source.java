package dev.oreslang;

import dev.oreslang.types.ConstructorDelegationRanks;
import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

final class ConstructorDelegationRanksTest {
    @Test void exhaustiveFunctionalGraphsAndRankVectors() {
        int graphs = 0, vectors = 0, accepted = 0;
        for (int n = 1; n <= 4; n++) {
            Set<Integer> vertices = new HashSet<>();
            for (int i = 0; i < n; i++) vertices.add(10 * i);
            int graphCount = pow(n + 1, n);
            for (int g = 0; g < graphCount; g++) {
                graphs++;
                int x = g;
                Map<Integer, Integer> edges = new HashMap<>();
                for (int i = 0; i < n; i++) {
                    int e = x % (n + 1) - 1;
                    x /= n + 1;
                    if (e >= 0) edges.put(10 * i, 10 * e);
                }
                Map<Integer, Integer> oracle = new HashMap<>();
                for (int v : vertices) {
                    int k = 0, cur = v;
                    while (edges.containsKey(cur) && k < n) {
                        cur = edges.get(cur); k++;
                    }
                    if (k < n) oracle.put(v, k);
                }
                if (oracle.size() == n) assertEquals(oracle, ConstructorDelegationRanks.certify(vertices, edges));
                else assertThrows(IllegalArgumentException.class, () -> ConstructorDelegationRanks.certify(vertices, edges));
                for (int r = 0; r < pow(n, n); r++) {
                    vectors++;
                    int y = r;
                    Map<Integer, Integer> ranks = new HashMap<>();
                    for (int i = 0; i < n; i++) { ranks.put(10 * i, y % n); y /= n; }
                    if (oracle.equals(ranks)) {
                        ConstructorDelegationRanks.validate(vertices, edges, ranks);
                        accepted++;
                    } else assertThrows(IllegalArgumentException.class,
                            () -> ConstructorDelegationRanks.validate(vertices, edges, ranks));
                }
            }
        }
        assertEquals(700, graphs);
        assertEquals(161766, vectors);
        assertEquals(145, accepted);
    }
    @Test void longSparseChainAndMalformedCertificates() {
        Set<Integer> vertices = new HashSet<>();
        Map<Integer, Integer> edges = new HashMap<>();
        for (int i = 0; i < 4096; i++) {
            vertices.add(i * 2);
            if (i > 0) edges.put(i * 2, (i - 1) * 2);
        }
        var ranks = ConstructorDelegationRanks.certify(vertices, edges);
        assertEquals(4095, ranks.get(8190).intValue());
        assertThrows(UnsupportedOperationException.class, () -> ranks.put(0, 1));
        assertThrows(IllegalArgumentException.class, () -> ConstructorDelegationRanks.certify(Set.of(0), Map.of(0, 1)));
        assertThrows(IllegalArgumentException.class, () -> ConstructorDelegationRanks.validate(Set.of(0), Map.of(), Map.of(0, 1)));
        assertEquals(Map.of(), ConstructorDelegationRanks.certify(Set.of(), Map.of()));
    }
    private static int pow(int x, int n) { int v = 1; while(n-- > 0) v *= x; return v; }
}
