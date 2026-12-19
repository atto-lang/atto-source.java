package dev.oreslang.nodes;

import org.junit.jupiter.api.Test;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** Guest output and debug formatting must tolerate cyclic owned graphs. */
final class CycleSafeDisplayTest {
    @Test
    void unchangedAcyclicContainerDisplay() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", "Node");
        map.put("values", List.of(1, 2));
        assertEquals("{name=Node, values=[1, 2]}",
                OresEvalRootNode.CycleSafeDisplay.render(map));
    }

    @Test
    void selfAndMutualCyclesAreBounded() {
        List<Object> self = new ArrayList<>();
        self.add(self);
        assertEquals("[<cycle>]", OresEvalRootNode.CycleSafeDisplay.render(self));
        Map<String, Object> left = new LinkedHashMap<>();
        List<Object> right = new ArrayList<>();
        left.put("right", right);
        right.add(left);
        assertEquals("{right=[<cycle>]}", OresEvalRootNode.CycleSafeDisplay.render(left));
    }

    @Test
    void duplicatedAcyclicSubgraphsAreNotCycles() {
        List<Integer> leaf = List.of(1, 2);
        assertEquals("[[1, 2], [1, 2]]",
                OresEvalRootNode.CycleSafeDisplay.render(List.of(leaf, leaf)));
    }

    @Test
    void outputIsBoundedByDepthAndCharacters() {
        Object nested = "leaf";
        for (int i = 0; i < 150; i++) nested = List.of(nested);
        assertTrue(OresEvalRootNode.CycleSafeDisplay.render(nested).contains("<truncated>"));
        assertTrue(OresEvalRootNode.CycleSafeDisplay.render("x".repeat(200000)).length() <= 65536);
    }

    @Test
    void lazyCollectionStopsBeforeProbingOrReadingPastNodeBudget() {
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger probes = new AtomicInteger();
        List<Integer> lazy = new AbstractList<>() {
            @Override public int size() { return Integer.MAX_VALUE; }
            @Override public Integer get(int index) { throw new AssertionError("unexpected indexed read"); }
            @Override public Iterator<Integer> iterator() {
                return new Iterator<>() {
                    @Override public boolean hasNext() {
                        assertTrue(probes.incrementAndGet() <= 8191, "probe after exhausted budget");
                        return true;
                    }
                    @Override public Integer next() {
                        assertTrue(reads.incrementAndGet() <= 8191, "read after exhausted budget");
                        return 0;
                    }
                };
            }
        };
        String rendered = OresEvalRootNode.CycleSafeDisplay.render(lazy);
        assertEquals(8191, reads.get());
        assertEquals(8191, probes.get());
        assertTrue(rendered.contains("<truncated>"));
        assertTrue(rendered.length() <= 65536);
    }

    @Test
    void mapValueIsNotReadWhenKeyConsumesLastNode() {
        AtomicInteger keys = new AtomicInteger();
        AtomicInteger values = new AtomicInteger();
        Map<Integer, Integer> lazy = new AbstractMap<>() {
            @Override public Set<Entry<Integer, Integer>> entrySet() {
                return new AbstractSet<>() {
                    @Override public int size() { return Integer.MAX_VALUE; }
                    @Override public Iterator<Entry<Integer, Integer>> iterator() {
                        return new Iterator<>() {
                            @Override public boolean hasNext() { return true; }
                            @Override public Entry<Integer, Integer> next() {
                                return new Entry<>() {
                                    @Override public Integer getKey() {
                                        return keys.incrementAndGet();
                                    }
                                    @Override public Integer getValue() {
                                        assertTrue(values.incrementAndGet() <= 4095,
                                                "value read after node budget consumed");
                                        return 0;
                                    }
                                    @Override public Integer setValue(Integer value) {
                                        throw new UnsupportedOperationException();
                                    }
                                };
                            }
                        };
                    }
                };
            }
        };
        String rendered = OresEvalRootNode.CycleSafeDisplay.render(lazy);
        assertEquals(4096, keys.get());
        assertEquals(4095, values.get());
        assertTrue(rendered.contains("<truncated>"));
        assertTrue(rendered.length() <= 65536);
    }

}
