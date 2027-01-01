package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

final class InvertedRowsTest {
    private static Map<String, Object> row(Object x, Object live, Object name) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("x", x);
        row.put("live", live);
        row.put("name", name);
        return row;
    }

    private static InvertedRows rows(int count) {
        InvertedRows rows = new InvertedRows(List.of("x", "live", "name"));
        for (int i = 0; i < count; i++) rows.insert(i, row((long) i, i % 2 == 0, "n" + i));
        return rows;
    }

    @Test void eachFieldHasItsOwnArrayOfItsOwnType() {
        InvertedRows rows = rows(20);
        assertEquals(long.class, rows.columnType("x"));
        assertEquals(boolean.class, rows.columnType("live"));
        assertEquals(Object.class, rows.columnType("name"));
        InvertedRows numbers = new InvertedRows(List.of("d"));
        numbers.insert(0, Map.of("d", 1.5));
        assertEquals(double.class, numbers.columnType("d"));
        assertEquals(1.5, numbers.row(0).get("d"));
    }

    @Test void aRowReadsAndWritesTheColumns() {
        InvertedRows rows = rows(3);
        Map<String, Object> first = rows.row(1);
        assertEquals(1L, first.put("x", 50L));
        assertEquals(row(50L, false, "n1"), rows.row(1));
        assertEquals(0L, rows.row(0).get("x"));
        assertNull(first.get("other"));
        assertThrows(IllegalArgumentException.class, () -> first.put("other", 1L));
        assertTrue(InvertedRows.isRow(first));
        assertFalse(InvertedRows.isRow(new LinkedHashMap<>(first)));
    }

    @Test void aValueOfAnotherKindMovesTheColumnToReferences() {
        InvertedRows rows = rows(3);
        rows.row(1).put("x", "text");
        assertEquals(Object.class, rows.columnType("x"));
        assertEquals(List.of(0L, "text", 2L), List.of(
                rows.row(0).get("x"), rows.row(1).get("x"), rows.row(2).get("x")));
        rows.clear();
        rows.insert(0, row(7L, true, "again"));
        assertEquals(long.class, rows.columnType("x"));
    }

    @Test void appendingKeepsViewsAndRemovingEndsThem() {
        InvertedRows rows = rows(1);
        Map<String, Object> kept = rows.row(0);
        for (int i = 0; i < 100; i++) rows.insert(rows.size(), row(9L, true, "more"));
        kept.put("x", 5L);
        assertEquals(5L, rows.row(0).get("x"));
        for (Runnable change : List.<Runnable>of(() -> rows.remove(3), () -> rows.eraseSwap(3),
                () -> rows.replace(3, row(1L, true, "r")), () -> rows.insert(0, row(1L, true, "r")), rows::clear)) {
            Map<String, Object> old = rows.row(0);
            change.run();
            assertThrows(IllegalStateException.class, () -> old.get("x"));
            assertThrows(IllegalStateException.class, () -> old.put("x", 1L));
        }
    }

    @Test void aRowCanBeStoredAgainInTheSameColumns() {
        InvertedRows rows = rows(8);
        rows.insert(0, rows.row(7));
        assertEquals(row(7L, false, "n7"), rows.row(0));
        rows.replace(1, rows.row(0));
        assertEquals(rows.row(0), rows.row(1));
    }

    @Test void rowsOutsideAndObjectsWithOtherFieldsAreRefused() {
        InvertedRows rows = rows(2);
        for (int index : new int[] {-1, 2}) {
            assertThrows(IndexOutOfBoundsException.class, () -> rows.row(index));
            assertThrows(IndexOutOfBoundsException.class, () -> rows.remove(index));
            assertThrows(IndexOutOfBoundsException.class, () -> rows.eraseSwap(index));
        }
        assertThrows(IllegalArgumentException.class, () -> rows.insert(2, Map.of("x", 1L)));
        assertThrows(IllegalArgumentException.class,
                () -> rows.insert(2, Map.of("x", 1L, "live", true, "other", "n")));
        assertEquals(2, rows.size());
    }

    @Test void randomChangesMatchAListOfObjects() {
        Random random = new Random(20270101);
        InvertedRows rows = new InvertedRows(List.of("x", "live", "name"));
        List<Map<String, Object>> expected = new ArrayList<>();
        for (int step = 0; step < 20_000; step++) {
            int size = expected.size();
            int at = size == 0 ? 0 : random.nextInt(size);
            Map<String, Object> value = row(random.nextLong(), random.nextBoolean(), "s" + step);
            switch (size == 0 ? 0 : random.nextInt(size > 300 ? 6 : 4)) {
                case 0 -> { rows.insert(size, value); expected.add(value); }
                case 1 -> { rows.insert(at, value); expected.add(at, value); }
                case 2 -> { rows.replace(at, value); expected.set(at, value); }
                case 3 -> { rows.row(at).put("x", (long) step); expected.get(at).put("x", (long) step); }
                case 4 -> { rows.remove(at); expected.remove(at); }
                default -> {
                    rows.eraseSwap(at);
                    Map<String, Object> last = expected.removeLast();
                    if (at < expected.size()) expected.set(at, last);
                }
            }
            if (step % 500 == 0 || step == 19_999) {
                assertEquals(expected.size(), rows.size());
                for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i), rows.row(i), "row " + i);
            }
        }
    }
}
