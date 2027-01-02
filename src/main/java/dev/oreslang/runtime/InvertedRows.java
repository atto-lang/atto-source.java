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
public final class InvertedRows implements StepUndo.Part {
    private static final int FIRST_CAPACITY = 8;

    private final String[] names;
    private final Map<String, Integer> positions = new HashMap<>();
    /** Each is long[], double[], boolean[] or Object[]; null until the first row. */
    private final Object[] columns;
    private int capacity;
    private int size;
    private int generation;
    private StepUndo undo;
    /** The rows before the running step, or null if it has changed none. */
    private StepUndo.Positions before;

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

    public List<String> names() { return List.of(names); }

    /** A copy of one column. */
    public List<Object> column(String field) {
        Object column = columns[positions.get(field)];
        List<Object> cells = new java.util.ArrayList<>(size);
        for (int i = 0; i < size; i++) cells.add(load(column, i));
        return cells;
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
        changing(index, size);
        adopt(cells);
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
        changing(index, index + 1);
        adopt(cells);
        for (int i = 0; i < cells.length; i++) store(column(i, cells[i]), index, cells[i]);
        generation++;
    }

    /** Removes a row and moves the later ones down. */
    public void remove(int index) {
        check(index);
        changing(index, size);
        for (Object column : columns) System.arraycopy(column, index + 1, column, index, size - index - 1);
        dropLast();
    }

    /** Removes a row and puts the last one in its place. */
    public void eraseSwap(int index) {
        check(index);
        changing(index, index + 1);
        changing(size - 1, size);
        for (Object column : columns) System.arraycopy(column, size - 1, column, index, 1);
        dropLast();
    }

    /** Row {@code order[i]} becomes row {@code i}. */
    public void reorder(int[] order) {
        if (order.length != size) throw new IllegalArgumentException("an order of " + order.length + " rows for " + size);
        changing(0, size);
        for (Object column : columns) {
            if (column == null) continue;
            Object old = java.lang.reflect.Array.newInstance(column.getClass().getComponentType(), size);
            System.arraycopy(column, 0, old, 0, size);
            for (int at = 0; at < size; at++) System.arraycopy(old, order[at], column, at, 1);
        }
        generation++;
    }

    public void clear() {
        changing(0, size);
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

    private void changing(int from, int to) {
        if (undo == null) return;
        if (before == null) {
            undo.first(this);
            before = new StepUndo.Positions(size);
        }
        before.changing(from, to, size, this::cells);
    }

    private void adopt(Object[] cells) { if (undo != null) for (Object cell : cells) undo.adopt(cell); }

    private Object[] cells(int index) {
        Object[] cells = new Object[columns.length];
        for (int i = 0; i < cells.length; i++) cells[i] = load(columns[i], index);
        return cells;
    }

    @Override public StepUndo undoneBy() { return undo; }
    @Override public void undoneBy(StepUndo undo) {
        this.undo = undo;
        before = null;
    }

    /** Only a column of references can hold anything that changes. */
    @Override public Iterable<?> parts() {
        java.util.ArrayList<Object> parts = new java.util.ArrayList<>();
        for (Object column : columns) {
            if (column instanceof Object[] references) parts.addAll(Arrays.asList(references).subList(0, size));
        }
        return parts;
    }

    @Override public void commitStep() { before = null; }

    @Override public void rollbackStep() {
        int length = before.length();
        reserve(length);
        for (int at = length; at < size; at++) {
            for (Object column : columns) if (column instanceof Object[] references) references[at] = null;
        }
        // While there is no row, column() gives each column the type of the first value put back, as on insert.
        if (size > 0) size = length;
        for (var row : before.values().entrySet()) {
            Object[] cells = (Object[]) row.getValue();
            for (int i = 0; i < cells.length; i++) store(column(i, cells[i]), row.getKey(), cells[i]);
            size = length;
        }
        size = length;
        before = null;
        generation++;
    }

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
            changing(index, index + 1);
            if (undo != null) undo.adopt(value);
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
