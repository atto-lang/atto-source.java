package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;

/**
 * Single-threaded host reference ledger for generation-bound nested loans.
 * Descriptors form a static forest, with every child following its parent in
 * slot order. Direct access through a parent is conservatively frozen while
 * it has children. This is not source extraction, native allocation, guest
 * authority or concurrent runtime certification.
 */
final class NestedReborrowLedgerV2 {
    static final int MAX_OWNERS = 8, MAX_LOANS = 16;
    enum Kind { SHARED, EXCLUSIVE }
    record Descriptor(int owner, Kind kind, int parent) {}
    static final class OwnerToken {
        private final int slot;
        private final long generation;
        private OwnerToken(int slot, long generation) {
            this.slot = slot; this.generation = generation;
        }
        int slot() { return slot; }
        long generation() { return generation; }
    }
    static final class LoanToken {
        private final int slot;
        private final long generation;
        private final OwnerToken owner;
        private final LoanToken parent;
        private LoanToken(int slot, long generation, OwnerToken owner, LoanToken parent) {
            this.slot = slot; this.generation = generation; this.owner = owner; this.parent = parent;
        }
        int slot() { return slot; }
        long generation() { return generation; }
        OwnerToken owner() { return owner; }
        LoanToken parent() { return parent; }
    }
    record Snapshot(List<Long> ownerEpochs, List<Long> loanEpochs,
                    int activeOwners, int activeLoans) {
        Snapshot { ownerEpochs = List.copyOf(ownerEpochs); loanEpochs = List.copyOf(loanEpochs); }
    }

    private final List<Descriptor> descriptors;
    private final OwnerToken[] owners;
    private final LoanToken[] loans;
    private final long[] ownerEpoch, loanEpoch;
    private final long limit;

    NestedReborrowLedgerV2(int ownerCount, List<Descriptor> input) {
        this(ownerCount, input, Long.MAX_VALUE);
    }
    // A smaller limit permits exhaustive rollover-denial tests without
    // weakening the default signed-positive generation contract.
    NestedReborrowLedgerV2(int ownerCount, List<Descriptor> input, long generationLimit) {
        if (ownerCount < 0 || ownerCount > MAX_OWNERS || input == null
                || input.size() > MAX_LOANS || generationLimit <= 0) throw deny("inventory");
        try { descriptors = List.copyOf(input); }
        catch (NullPointerException e) { throw deny("null descriptor"); }
        if (descriptors.size() > MAX_LOANS) throw deny("loan budget");
        for (int i = 0; i < descriptors.size(); i++) {
            Descriptor d = descriptors.get(i);
            if (d.owner() < 0 || d.owner() >= ownerCount || d.kind() == null
                    || d.parent() < -1 || d.parent() >= i) throw deny("descriptor");
            if (d.parent() >= 0) {
                Descriptor parent = descriptors.get(d.parent());
                if (parent.owner() != d.owner()
                        || (parent.kind() == Kind.SHARED && d.kind() != Kind.SHARED))
                    throw deny("invalid parent descriptor");
            }
        }
        owners = new OwnerToken[ownerCount];
        loans = new LoanToken[descriptors.size()];
        ownerEpoch = new long[ownerCount]; loanEpoch = new long[loans.length];
        limit = generationLimit;
    }

    OwnerToken create(int slot) {
        ownerSlot(slot);
        if (owners[slot] != null) throw deny("active owner");
        if (ownerEpoch[slot] == limit) throw deny("owner generation exhausted");
        for (int i = 0; i < loans.length; i++)
            if (descriptors.get(i).owner() == slot && loans[i] != null) throw deny("outstanding loan");
        long next = ownerEpoch[slot] + 1;
        OwnerToken token = new OwnerToken(slot, next);
        ownerEpoch[slot] = next; owners[slot] = token;
        return token;
    }

    LoanToken borrow(OwnerToken owner, int slot) {
        requireOwner(owner);
        return acquire(owner, null, slot);
    }

    LoanToken reborrow(LoanToken parent, int slot) {
        requireLoan(parent);
        return acquire(parent.owner, parent, slot);
    }

    private LoanToken acquire(OwnerToken owner, LoanToken parent, int slot) {
        loanSlot(slot);
        Descriptor d = descriptors.get(slot);
        int parentSlot = parent == null ? -1 : parent.slot;
        if (d.owner() != owner.slot || d.parent() != parentSlot || loans[slot] != null)
            throw deny("loan slot or parent");
        if (loanEpoch[slot] == limit) throw deny("loan generation exhausted");
        // Root siblings and child siblings independently enforce uniqueness.
        // An exclusive ancestor remains live but inaccessible until its children retire.
        for (int i = 0; i < loans.length; i++) {
            Descriptor sibling = descriptors.get(i);
            if (loans[i] != null && sibling.owner() == owner.slot && sibling.parent() == parentSlot
                    && (d.kind() == Kind.EXCLUSIVE || sibling.kind() == Kind.EXCLUSIVE))
                throw deny("incompatible sibling");
        }
        long next = loanEpoch[slot] + 1;
        LoanToken token = new LoanToken(slot, next, owner, parent);
        loanEpoch[slot] = next; loans[slot] = token;
        return token;
    }

    private boolean hasChildren(LoanToken token) {
        for (LoanToken candidate : loans)
            if (candidate != null && candidate.parent == token) return true;
        return false;
    }

    void readOwner(OwnerToken owner) {
        requireOwner(owner);
        for (int i = 0; i < loans.length; i++)
            if (loans[i] != null && descriptors.get(i).owner() == owner.slot
                    && descriptors.get(i).parent() == -1
                    && descriptors.get(i).kind() == Kind.EXCLUSIVE) throw deny("exclusive root loan");
    }
    void readLoan(LoanToken loan) {
        requireLoan(loan);
        if (hasChildren(loan)) throw deny("parent frozen");
    }
    void release(LoanToken loan) {
        requireLoan(loan);
        if (hasChildren(loan)) throw deny("outstanding child");
        loans[loan.slot] = null;
    }
    void retire(OwnerToken owner) {
        requireOwner(owner);
        for (int i = 0; i < loans.length; i++)
            if (loans[i] != null && descriptors.get(i).owner() == owner.slot) throw deny("outstanding loan");
        owners[owner.slot] = null;
    }
    void suspend() {
        for (LoanToken loan : loans) if (loan != null) throw deny("loan across suspension");
    }
    void finish() {
        suspend();
        for (OwnerToken owner : owners) if (owner != null) throw deny("live owner at exit");
    }

    private void requireOwner(OwnerToken token) {
        if (token == null) throw deny("missing owner");
        ownerSlot(token.slot);
        if (owners[token.slot] != token || ownerEpoch[token.slot] != token.generation)
            throw deny("inactive or foreign owner generation");
    }
    private void requireLoan(LoanToken token) {
        if (token == null) throw deny("missing loan");
        requireOwner(token.owner);
        LoanToken child = token;
        // Descriptor order bounds the walk; every edge authenticates the
        // exact current parent activation, not merely its slot or counter.
        for (int depth = 0; depth < MAX_LOANS; depth++) {
            loanSlot(child.slot);
            if (loans[child.slot] != child || loanEpoch[child.slot] != child.generation
                    || child.owner != token.owner) throw deny("inactive or foreign loan generation");
            Descriptor d = descriptors.get(child.slot);
            if (d.owner() != child.owner.slot) throw deny("loan owner");
            if (d.parent() == -1) {
                if (child.parent != null) throw deny("unexpected parent");
                return;
            }
            if (child.parent == null || child.parent.slot != d.parent())
                throw deny("parent identity");
            child = child.parent;
        }
        throw deny("parent depth");
    }
    private void ownerSlot(int i) {
        if (i < 0 || i >= owners.length) throw deny("owner slot");
    }
    private void loanSlot(int i) {
        if (i < 0 || i >= loans.length) throw deny("loan slot");
    }
    Snapshot snapshot() {
        var oe = new ArrayList<Long>();
        var le = new ArrayList<Long>();
        int activeOwners = 0, activeLoans = 0;
        for (int i = 0; i < owners.length; i++) {
            oe.add(ownerEpoch[i]);
            if (owners[i] != null) activeOwners |= 1 << i;
        }
        for (int i = 0; i < loans.length; i++) {
            le.add(loanEpoch[i]);
            if (loans[i] != null) activeLoans |= 1 << i;
        }
        return new Snapshot(oe, le, activeOwners, activeLoans);
    }
    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_NESTED_REBORROW_V2: " + why);
    }
}
