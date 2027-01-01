package dev.oreslang.runtime;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * The objects of one {@code InvertedArray<T>}, stored as one array per field
 * (atto-spec chapter 27). There is no object per row: {@link #row} gives a view
 * that reads and writes the columns, so ordinary methods run on it unchanged.
 *
 * <p>A view belongs to the row that was there when it was made. Once a row is
 * removed or replaced, every older view fails instead of showing another row.
 * Appending moves no row, so it ends no view.</p>
 *
 * <p>An int column is a {@code long[]}, a float column a {@code double[]} and a
 * bool column a {@code boolean[]}. Text, enums and a field that has held values
 * of different Java classes use an {@code Object[]}. Not synchronized: like the
 * array that owns it, it is used by one task at a time.</p>
 */
public final class InvertedRows {
    private static final int FIRST_CAPACITY = 8;

    private final String[] names;
    private final Map<String, Integer> positions = new HashMap<>();
    /** Each is long[], double[], boolean[] or Object[]; null until the first row. */
    private final Object[] columns;
    private int capacity;
    private int size;
    private int generation;

    public InvertedRows(List<String> fields) {
        names = fields.toArray(String[]::new);
        columns = new Object[names.length];
        for (int i = 0; i < names.length; i++) {
            if (positions.put(names[i], i) != null) {
                throw new IllegalArgumentException("duplicate column " + names[i]);
            }
        }
    }

    public int size() { return size; }

    /** The Java element type of a column, or null while it has no row. For tests. */
    public Class<?> columnType(String field) {
        Object column = columns[positions.get(field)];
        return column == null ? null : column.getClass().getComponentType();
    }

    public void reserve(int rows) {
        if (rows <= capacity) return;
        capacity = rows;
        for (int i = 0; i < columns.length; i++) columns[i] = resized(columns[i], rows);
    }

    /** Puts the values of one object at {@code index} and moves the later rows up. */
    public void insert(int index, Map<String, Object> values) {
        if (index < 0 || index > size) throw outside(index);
        // Read every value first: they may come from a row of this store.
        Object[] cells = valuesOf(values);
        if (size == capacity) reserve(Math.max(FIRST_CAPACITY, Math.addExact(capacity, capacity >> 1)));
        for (int i = 0; i < cells.length; i++) {
            Object column = column(i, cells[i]);
            System.arraycopy(column, index, column, index + 1, size - index);
            store(column, index, cells[i]);
        }
        if (index < size) generation++;
        size++;
    }

    public void replace(int index, Map<String, Object> values) {
        check(index);
        Object[] cells = valuesOf(values);
        for (int i = 0; i < cells.length; i++) store(column(i, cells[i]), index, cells[i]);
        generation++;
    }

    /** Removes a row and moves the later ones down. */
    public void remove(int index) {
        check(index);
        for (Object column : columns) System.arraycopy(column, index + 1, column, index, size - index - 1);
        dropLast();
    }

    /** Removes a row and puts the last one in its place. */
    public void eraseSwap(int index) {
        check(index);
        for (Object column : columns) System.arraycopy(column, size - 1, column, index, 1);
        dropLast();
    }

    public void clear() {
        Arrays.fill(columns, null);
        capacity = 0;
        size = 0;
        generation++;
    }

    /** A view of the row, as the field map of an object. */
    public Map<String, Object> row(int index) {
        check(index);
        return new Row(index, generation);
    }

    /** True if {@code fields} is a view of a stored row rather than an object's own fields. */
    public static boolean isRow(Map<String, Object> fields) { return fields instanceof Row; }

    private void dropLast() {
        size--;
        for (Object column : columns) if (column instanceof Object[] references) references[size] = null;
        generation++;
    }

    private Object[] valuesOf(Map<String, Object> values) {
        if (values.size() != names.length) {
            throw new IllegalArgumentException("an object with other fields cannot be stored in these columns");
        }
        Object[] cells = new Object[names.length];
        for (int i = 0; i < names.length; i++) {
            cells[i] = values.get(names[i]);
            if (cells[i] == null && !values.containsKey(names[i])) {
                throw new IllegalArgumentException("the object has no field " + names[i]);
            }
        }
        return cells;
    }

    /** The column, in a form that can hold {@code value}. */
    private Object column(int at, Object value) {
        Object column = columns[at];
        if (column == null || size == 0) {
            column = switch (value) {
                case Long ignored -> new long[capacity];
                case Double ignored -> new double[capacity];
                case Boolean ignored -> new boolean[capacity];
                case null, default -> new Object[capacity];
            };
        }
        boolean fits = switch (column) {
            case long[] ignored -> value instanceof Long;
            case double[] ignored -> value instanceof Double;
            case boolean[] ignored -> value instanceof Boolean;
            default -> true;
        };
        if (!fits) {
            Object[] references = new Object[capacity];
            for (int i = 0; i < size; i++) references[i] = load(column, i);
            column = references;
        }
        return columns[at] = column;
    }

    private static Object resized(Object column, int rows) {
        return switch (column) {
            case null -> null;
            case long[] cells -> Arrays.copyOf(cells, rows);
            case double[] cells -> Arrays.copyOf(cells, rows);
            case boolean[] cells -> Arrays.copyOf(cells, rows);
            default -> Arrays.copyOf((Object[]) column, rows);
        };
    }

    private static Object load(Object column, int index) {
        if (column instanceof long[] cells) return cells[index];
        if (column instanceof double[] cells) return cells[index];
        if (column instanceof boolean[] cells) return cells[index];
        return ((Object[]) column)[index];
    }

    private static void store(Object column, int index, Object value) {
        if (column instanceof long[] cells) cells[index] = (Long) value;
        else if (column instanceof double[] cells) cells[index] = (Double) value;
        else if (column instanceof boolean[] cells) cells[index] = (Boolean) value;
        else ((Object[]) column)[index] = value;
    }

    private void check(int index) { if (index < 0 || index >= size) throw outside(index); }

    private IndexOutOfBoundsException outside(int index) {
        return new IndexOutOfBoundsException("row " + index + " outside length " + size);
    }

    private final class Row extends AbstractMap<String, Object> {
        private final int index;
        private final int made;

        private Row(int index, int made) {
            this.index = index;
            this.made = made;
        }

        private void live() {
            if (made != generation) {
                throw new IllegalStateException(
                        "E_INVERTED_ROW: this row was removed or replaced while it was borrowed");
            }
        }

        private Object cell(int at) {
            live();
            return load(columns[at], index);
        }

        @Override public int size() { return names.length; }
        @Override public boolean containsKey(Object name) { return positions.containsKey(name); }

        @Override public Object get(Object name) {
            Integer at = positions.get(name);
            return at == null ? null : cell(at);
        }

        @Override public Object put(String name, Object value) {
            Integer at = positions.get(name);
            if (at == null) throw new IllegalArgumentException("unknown field " + name);
            Object old = cell(at);
            store(column(at, value), index, value);
            return old;
        }

        @Override public Set<Entry<String, Object>> entrySet() {
            return new AbstractSet<>() {
                @Override public int size() { return names.length; }
                @Override public Iterator<Entry<String, Object>> iterator() {
                    return new Iterator<>() {
                        private int next;
                        @Override public boolean hasNext() { return next < names.length; }
                        @Override public Entry<String, Object> next() {
                            if (next == names.length) throw new NoSuchElementException();
                            return new SimpleImmutableEntry<>(names[next], cell(next++));
                        }
                    };
                }
            };
        }
    }
}
