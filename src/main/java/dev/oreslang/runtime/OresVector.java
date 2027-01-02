package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded storage for the built-in Oreslang Vector[T] in the interpreter.
 *
 * <p>Uses ArrayList's checked growth and keeps the declared logical capacity
 * separate from its private implementation capacity. Compilation remains
 * responsible for element types, moves, and projected borrow lifetimes; this
 * class does not make arbitrary Java aliases safe to mutate.</p>
 *
 * <p>The strong exception guarantee applies to quota failures: a rejected
 * append/insert/reservation leaves the elements and logical capacity intact.
 * Allocator failures are propagated before the logical reserve is published.</p>
 */
public final class OresVector extends ArrayList<Object> {
    /** ArrayList's largest practical backing allocation bound. */
    public static final int MAX_CAPACITY = Integer.MAX_VALUE - 8;

    private final int maxCapacity;
    private int reservedCapacity;
    // Active map/filter/reduce reads of this vector; growth and element writes
    // are refused until they end, exactly as for the other guest sequences.
    private final AtomicInteger readLoans = new AtomicInteger();

    public OresVector(int maxCapacity, int inlineCapacity) {
        super(0);
        if (maxCapacity < 0 || maxCapacity > MAX_CAPACITY) {
            throw new IllegalArgumentException("Vector max_capacity out of range: " + maxCapacity);
        }
        if (inlineCapacity < 0 || inlineCapacity > maxCapacity) {
            throw new IllegalArgumentException("Vector inline_capacity exceeds max_capacity");
        }
        this.maxCapacity = maxCapacity;
        reserve(inlineCapacity);
    }

    public int maxCapacity() {
        return maxCapacity;
    }

    public int reservedCapacity() {
        return reservedCapacity;
    }

    public void reserve(int requiredCapacity) {
        if (requiredCapacity < 0 || requiredCapacity > maxCapacity) {
            throw new IllegalArgumentException(
                    "Vector capacity " + requiredCapacity + " exceeds max_capacity=" + maxCapacity);
        }
        if (requiredCapacity <= reservedCapacity) return;
        // Only commit the logical reservation after allocation succeeds.
        super.ensureCapacity(requiredCapacity);
        reservedCapacity = requiredCapacity;
    }

    @Override
    public void ensureCapacity(int requiredCapacity) {
        reserve(requiredCapacity);
    }

    public void acquireRead() {
        readLoans.incrementAndGet();
    }

    public void releaseRead() {
        if (readLoans.getAndUpdate(count -> Math.max(0, count - 1)) <= 0) {
            throw new IllegalStateException("unbalanced collection read loan");
        }
    }

    private void requireNoReadLoan() {
        if (readLoans.get() != 0) {
            throw new IllegalStateException(
                    "collection mutation during map/filter/reduce read loan is forbidden");
        }
    }

    private void admitAdditional(int additional) {
        requireNoReadLoan();
        if (additional < 0 || (long) size() + additional > maxCapacity) {
            throw new IllegalArgumentException("Vector growth exceeds max_capacity=" + maxCapacity);
        }
    }

    private void recordGrowth() {
        if (size() > reservedCapacity) reservedCapacity = size();
    }

    @Override
    public boolean add(Object value) {
        admitAdditional(1);
        boolean added = super.add(value);
        recordGrowth();
        return added;
    }

    @Override
    public void add(int index, Object value) {
        admitAdditional(1);
        super.add(index, value);
        recordGrowth();
    }

    @Override
    public boolean addAll(Collection<?> values) {
        Objects.requireNonNull(values, "Vector.addAll values");
        // size() is not an authority: a caller may supply a Collection whose
        // toArray() contains more elements than its reported size. Snapshot
        // first, then check the actual pending insertion count before mutating.
        admitAdditional(values.size());
        Object[] snapshot = values.toArray().clone();
        admitAdditional(snapshot.length);
        boolean changed = super.addAll(Arrays.asList(snapshot));
        if (changed) recordGrowth();
        return changed;
    }

    @Override
    public boolean addAll(int index, Collection<?> values) {
        Objects.requireNonNull(values, "Vector.addAll values");
        admitAdditional(values.size());
        Object[] snapshot = values.toArray().clone();
        admitAdditional(snapshot.length);
        boolean changed = super.addAll(index, Arrays.asList(snapshot));
        if (changed) recordGrowth();
        return changed;
    }

    @Override
    public Object set(int index, Object value) {
        requireNoReadLoan();
        return super.set(index, value);
    }

    @Override
    public Object remove(int index) {
        requireNoReadLoan();
        return super.remove(index);
    }

    @Override
    public boolean remove(Object value) {
        requireNoReadLoan();
        return super.remove(value);
    }

    @Override
    public void clear() {
        requireNoReadLoan();
        super.clear();
    }

    public void push(Object value) {
        add(value);
    }

    public Object pop() {
        if (isEmpty()) throw new IllegalStateException("Vector is empty");
        return remove(size() - 1);
    }
}
