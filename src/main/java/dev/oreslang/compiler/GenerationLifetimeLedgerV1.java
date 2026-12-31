package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;

/**
 * Single-threaded host reference ledger for activation identity, separate
 * from the static CFG verifier. Tokens are opaque instance identities, not
 * native addresses. No runtime allocator, guest authority or concurrency
 * certification. Slots may be reused, generations never wrap or reset.
 */
final class GenerationLifetimeLedgerV1 {
    static final int MAX_OWNERS = 8, MAX_LOANS = 16;
    enum Kind { SHARED, EXCLUSIVE }
    record Descriptor(int owner, Kind kind) {}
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
        private LoanToken(int slot, long generation, OwnerToken owner) {
            this.slot = slot; this.generation = generation; this.owner = owner;
        }
        int slot() { return slot; }
        long generation() { return generation; }
        OwnerToken owner() { return owner; }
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

    GenerationLifetimeLedgerV1(int ownerCount, List<Descriptor> input) {
        this(ownerCount, input, Long.MAX_VALUE);
    }
    // A smaller limit permits exhaustive rollover-denial tests without
    // weakening the default signed-positive generation contract.
    GenerationLifetimeLedgerV1(int ownerCount, List<Descriptor> input, long generationLimit) {
        if (ownerCount < 0 || ownerCount > MAX_OWNERS || input == null
                || input.size() > MAX_LOANS || generationLimit <= 0) throw deny("inventory");
        try { descriptors = List.copyOf(input); }
        catch (NullPointerException e) { throw deny("null descriptor"); }
        if (descriptors.size() > MAX_LOANS) throw deny("loan budget");
        for (Descriptor d : descriptors)
            if (d.owner() < 0 || d.owner() >= ownerCount || d.kind() == null)
                throw deny("descriptor");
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
        loanSlot(slot);
        Descriptor d = descriptors.get(slot);
        if (d.owner() != owner.slot || loans[slot] != null) throw deny("loan slot");
        if (loanEpoch[slot] == limit) throw deny("loan generation exhausted");
        for (int i = 0; i < loans.length; i++) {
            if (loans[i] != null && descriptors.get(i).owner() == owner.slot
                    && (d.kind() == Kind.EXCLUSIVE || descriptors.get(i).kind() == Kind.EXCLUSIVE))
                throw deny("incompatible loan");
        }
        long next = loanEpoch[slot] + 1;
        LoanToken token = new LoanToken(slot, next, owner);
        loanEpoch[slot] = next; loans[slot] = token;
        return token;
    }

    void readOwner(OwnerToken owner) {
        requireOwner(owner);
        for (int i = 0; i < loans.length; i++)
            if (loans[i] != null && descriptors.get(i).owner() == owner.slot
                    && descriptors.get(i).kind() == Kind.EXCLUSIVE) throw deny("exclusive loan");
    }
    void readLoan(LoanToken loan) { requireLoan(loan); }
    void release(LoanToken loan) {
        requireLoan(loan);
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
        loanSlot(token.slot);
        if (loans[token.slot] != token || loanEpoch[token.slot] != token.generation)
            throw deny("inactive or foreign loan generation");
        requireOwner(token.owner);
        if (descriptors.get(token.slot).owner() != token.owner.slot) throw deny("loan owner");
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
        return new IllegalArgumentException("E_GENERATION_LIFETIME_V1: " + why);
    }
}
