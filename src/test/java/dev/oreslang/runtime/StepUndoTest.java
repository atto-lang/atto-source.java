package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Random steps, some of which fail, compared with a copy taken before each. */
final class StepUndoTest {
    private static Map<String, Object> row(Random random) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("n", random.nextLong(100));
        row.put("f", random.nextDouble());
        row.put("b", random.nextBoolean());
        row.put("t", random.nextInt(4) == 0 ? (Object) random.nextLong(9) : "t" + random.nextInt(9));
        return row;
    }

    private static List<Map<String, Object>> copy(InvertedRows rows) {
        List<Map<String, Object>> copy = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) copy.add(new LinkedHashMap<>(rows.row(i)));
        return copy;
    }

    @Test void rowsComeBack() {
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            StepUndo undo = new StepUndo(value -> null);
            InvertedRows rows = new InvertedRows(List.of("n", "f", "b", "t"));
            undo.adopt(rows);
            for (int step = 0; step < 20; step++) {
                var before = copy(rows);
                for (int i = random.nextInt(25); i > 0; i--) {
                    int size = rows.size();
                    switch (size == 0 ? 0 : random.nextInt(12)) {
                        case 0, 1, 2, 3 -> rows.insert(size, row(random));
                        case 4 -> rows.insert(random.nextInt(size), row(random));
                        case 5 -> rows.replace(random.nextInt(size), row(random));
                        case 6 -> rows.remove(random.nextInt(size));
                        case 7 -> rows.eraseSwap(random.nextInt(size));
                        case 8 -> rows.remove(size - 1);
                        case 9 -> { if (random.nextInt(5) == 0) rows.clear(); }
                        default -> rows.row(random.nextInt(size)).put("t", random.nextBoolean() ? "x" : (Object) 5L);
                    }
                }
                if (random.nextBoolean()) undo.commit();
                else {
                    undo.rollback();
                    assertEquals(before, copy(rows), "seed " + seed + " step " + step);
                }
            }
        }
    }

    @Test void mapsComeBackInTheirOrder() {
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            StepUndo undo = new StepUndo(value -> null);
            OresKeyedMap<String, Object> map = OresKeyedMap.stringKeys();
            undo.adopt(map);
            for (int step = 0; step < 20; step++) {
                var before = map.entrySnapshot();
                for (int i = random.nextInt(12); i > 0; i--) {
                    String key = "k" + random.nextInt(12);
                    switch (random.nextInt(9)) {
                        case 0, 1 -> map.remove(key);
                        case 2 -> map.putAll(Map.of(key, 1L, "z", 2L));
                        case 3 -> { if (random.nextInt(4) == 0) map.clear(); }
                        default -> map.put(key, random.nextLong(99));
                    }
                }
                if (random.nextBoolean()) undo.commit();
                else {
                    undo.rollback();
                    assertEquals(before, map.entrySnapshot(), "seed " + seed + " step " + step);
                }
            }
        }
    }

    @Test void listsComeBack() {
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            List<Object> items = new ArrayList<>();
            for (int step = 0; step < 20; step++) {
                List<Object> before = List.copyOf(items);
                var positions = new StepUndo.Positions(items.size());
                for (int i = random.nextInt(25); i > 0; i--) {
                    int size = items.size(), at = size == 0 ? 0 : random.nextInt(size);
                    switch (size == 0 ? 0 : random.nextInt(8)) {
                        case 0, 1, 2 -> { positions.changing(size, size, size, items::get); items.add(random.nextLong(99)); }
                        case 3 -> { positions.changing(at, size, size, items::get); items.add(at, 1000L); }
                        case 4 -> { positions.changing(at, size, size, items::get); items.remove(at); }
                        case 5 -> { positions.changing(size - 1, size, size, items::get); items.remove(size - 1); }
                        default -> { positions.changing(at, at + 1, size, items::get); items.set(at, random.nextLong(99)); }
                    }
                }
                assertTrue(positions.values().size() <= before.size());
                if (random.nextBoolean()) {
                    StepUndo.restore(items, positions);
                    assertEquals(before, items, "seed " + seed + " step " + step);
                }
            }
        }
    }

    /** What another value holds is found when it is stored, and a value that can change unseen is not covered. */
    @Test void storedValuesAreFollowed() {
        StepUndo undo = new StepUndo(value -> value instanceof List<?> list ? list : null);
        OresKeyedMap<String, Object> outer = OresKeyedMap.stringKeys(), inner = OresKeyedMap.stringKeys();
        undo.adopt(outer);
        outer.put("in", List.of(List.of(inner)));
        assertSame(undo, inner.undoneBy());
        assertTrue(undo.covers(outer, value -> false));
        undo.commit();
        inner.put("a", 1L);
        undo.rollback();
        assertEquals(0, inner.size());
        outer.put("other", new Object());
        assertFalse(undo.covers(outer, value -> false));
    }
}
