package dev.oreslang.compiler;

import java.util.List;
import java.util.Objects;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;

/** Bounded, single-threaded structural adapter. Token identity is local to this
 * ledger; ordinal/sequence alone never authorizes an operation. The underlying
 * disposition and handler evidence are modeled, not compiler-attested. */
public final class NominalOccurrenceLedgerV1 {
    public static final class Token {
        private final int slot;
        private final long sequence;
        private Token(int slot, long sequence) {
            this.slot = slot;
            this.sequence = sequence;
        }
        public int slot() { return slot; }
        public long sequence() { return sequence; }
    }
    private record Entry(Token token, NominalClaimLedgerV1 ledger, Token primary) {}
    private final Snapshot snapshot;
    private final String path;
    private final Entry[] entries;
    private final long sequenceLimit;
    private long issued;
    private final SupervisorHandoff supervisorHandoff;
    // The emergency cell is embedded in the ledger and never reused after sealing.
    private boolean reserved;
    private Origin emergencyOrigin;
    private Token emergencyPrimary;
    private EmergencyReason emergencyReason;
    private static final Emergency CONTAINED = Emergency.CONTAINED;
    private static final Emergency BUSY = Emergency.SEALED_OR_BUSY;
    private static final EmergencyReason ALLOCATION_FAILURE = EmergencyReason.ALLOCATION_FAILURE;

    public NominalOccurrenceLedgerV1(Snapshot snapshot, String path, int capacity, long sequenceLimit) {
        this.snapshot = Objects.requireNonNull(snapshot);
        if (path == null || !path.matches("[0-9a-f]{64}") || capacity < 1 || capacity > 4
                || sequenceLimit < 1) throw new IllegalArgumentException("invalid occurrence ledger bounds");
        this.path = path;
        this.entries = new Entry[capacity];
        this.sequenceLimit = sequenceLimit;
        this.supervisorHandoff = new SupervisorHandoff(this);
    }
    public enum Refusal { INVALID_PATH, INVALID_PRIMARY, PRIMARY_NOT_LIVE, INVALID_ORIGIN, CAPACITY, SEQUENCE_EXHAUSTED }
    public sealed interface Admission permits Accepted, Unadmitted, Emergency {}
    public enum Emergency implements Admission { CONTAINED, SEALED_OR_BUSY }
    public enum EmergencyReason { CAPACITY, SEQUENCE_EXHAUSTED, ALLOCATION_FAILURE }
    public record Accepted(Token token) implements Admission {
        public Accepted { Objects.requireNonNull(token); }
    }
    /** Modeled nominal origin only; a refusal is not a runtime containment receipt. */
    public record Unadmitted(Refusal reason, Origin origin) implements Admission {
        public Unadmitted { Objects.requireNonNull(reason); }
    }

    /** Compatibility interface for existing callers. Do not use for produced errors. */
    public Token issue(String expectedPath, Origin origin) {
        Admission result = tryIssue(expectedPath, origin);
        return result instanceof Accepted accepted ? accepted.token() : null;
    }
    /** Compatibility interface for existing callers. Do not discard produced errors. */
    public Token issueCleanup(String expectedPath, Token primary, Origin origin) {
        Admission result = tryIssueCleanup(expectedPath, primary, origin);
        return result instanceof Accepted accepted ? accepted.token() : null;
    }
    public Admission tryIssue(String expectedPath, Origin origin) {
        if (locked()) return BUSY;
        return issueInternal(expectedPath, origin, null, null);
    }
    /** A cleanup failure is a distinct occurrence linked to an already-live primary.
     * Refusal returns the original nominal origin and leaves all existing claims unchanged. */
    public Admission tryIssueCleanup(String expectedPath, Token primary, Origin origin) {
        if (locked()) return BUSY;
        return cleanupInternal(expectedPath, primary, origin, null);
    }
    private Admission cleanupInternal(String expectedPath, Token primary, Origin origin,
                                      java.util.function.IntConsumer checkpoint) {
        if (!path.equals(expectedPath)) return new Unadmitted(Refusal.INVALID_PATH, origin);
        Entry e = resolve(expectedPath, primary);
        if (e == null) return new Unadmitted(Refusal.INVALID_PRIMARY, origin);
        if (e.ledger().outstanding() != 1) return new Unadmitted(Refusal.PRIMARY_NOT_LIVE, origin);
        return issueInternal(expectedPath, origin, primary, checkpoint);
    }

    /** Preallocated, single-use capability. Construct and safely publish to the
     * intended supervisor before actor execution. Only the actor owner may offer;
     * no general concurrent access to an unsealed ledger is supported. The CAS
     * publishes the complete frozen ledger; possession is not actor authentication. */
    public static final class SupervisorHandoff {
        private static final int LOCAL = 0, OFFERED = 1, CLAIMED = 2;
        private final NominalOccurrenceLedgerV1 ledger;
        private final java.util.concurrent.atomic.AtomicInteger phase = new java.util.concurrent.atomic.AtomicInteger(LOCAL);
        private SupervisorHandoff(NominalOccurrenceLedgerV1 ledger) { this.ledger = ledger; }
        private boolean offer() { return phase.compareAndSet(LOCAL, OFFERED); }
        /** Exactly one claimant receives the existing sealed ledger. No new receipt. */
        public NominalOccurrenceLedgerV1 claim() {
            return phase.compareAndSet(OFFERED, CLAIMED) ? ledger : null;
        }
        public boolean claimed() { return phase.get() == CLAIMED; }
    }
    public SupervisorHandoff supervisorHandoff() { return supervisorHandoff; }
    /** Actor-owned publication after containment completed, not actor termination evidence. */
    public boolean offerToSupervisor(String expectedPath) {
        return path.equals(expectedPath) && sealed() && !reserved && supervisorHandoff.offer();
    }
    /** Includes the emergency cell, even though it has no ordinary sequence. */
    public int retainedResponsibility() { return outstanding() + (sealed() ? 1 : 0); }

    private boolean locked() { return reserved || emergencyReason != null; }
    public boolean sealed() { return emergencyReason != null; }
    public Origin containedOrigin() { return sealed() ? emergencyOrigin : null; }
    public Token containedPrimary() { return sealed() ? emergencyPrimary : null; }
    public EmergencyReason containmentReason() { return emergencyReason; }

    /** Opt-in containment of one offered origin. CONTAINED means the ledger is
     * terminally sealed, not that the origin is authenticated or discharged.
     * SEALED_OR_BUSY leaves the offered origin with the caller. */
    public Admission admitOrContain(String expectedPath, Origin origin) {
        return guardedAdmission(expectedPath, null, origin, false, null);
    }
    public Admission admitCleanupOrContain(String expectedPath, Token primary, Origin origin) {
        return guardedAdmission(expectedPath, primary, origin, true, null);
    }
    // Package-local deterministic fault injection; production entrypoints pass null.
    Admission guardedAdmission(String expectedPath, Token primary, Origin origin,
                               boolean cleanup, java.util.function.IntConsumer checkpoint) {
        if (locked()) return BUSY;
        if (origin == null) return new Unadmitted(Refusal.INVALID_ORIGIN, null);
        // Root callers cannot supply a parent; cleanup parents may be unverified
        // if OOM interrupts validation. Containment is explicitly not admission.
        emergencyOrigin = origin;
        emergencyPrimary = cleanup ? primary : null;
        reserved = true;
        try {
            return cleanup
                ? cleanupInternal(expectedPath, primary, origin, checkpoint)
                : issueInternal(expectedPath, origin, null, checkpoint);
        } catch (OutOfMemoryError failure) {
            // Only pre-publication allocation sites can throw here.
            // Preinitialized result and existing references; no allocation in this branch.
            emergencyReason = ALLOCATION_FAILURE;
            return CONTAINED;
        } finally {
            if (!sealed()) {
                emergencyOrigin = null;
                emergencyPrimary = null;
            }
            reserved = false;
        }
    }
    private static void checkpoint(java.util.function.IntConsumer hook, int stage) {
        if (hook != null) hook.accept(stage);
    }

    private boolean validOrigin(Origin origin) {
        return origin != null && snapshot.local(origin.payload());
    }
    private Admission exhausted(Refusal reason, EmergencyReason emergency, Origin origin) {
        if (reserved) {
            emergencyReason = emergency;
            return CONTAINED;
        }
        return new Unadmitted(reason, origin);
    }
    private Admission issueInternal(String expectedPath, Origin origin, Token primary,
                                    java.util.function.IntConsumer hook) {
        checkpoint(hook, 0);
        if (!path.equals(expectedPath)) return new Unadmitted(Refusal.INVALID_PATH, origin);
        if (!validOrigin(origin)) return new Unadmitted(Refusal.INVALID_ORIGIN, origin);
        if (issued == sequenceLimit) return exhausted(Refusal.SEQUENCE_EXHAUSTED, EmergencyReason.SEQUENCE_EXHAUSTED, origin);
        for (int i = 0; i < entries.length; i++) {
            if (entries[i] != null) continue;
            long next = issued + 1; // issued < sequenceLimit <= Long.MAX_VALUE
            var ledger = new NominalClaimLedgerV1(snapshot,path,List.of(origin));
            checkpoint(hook, 1);
            var token = new Token(i,next);
            checkpoint(hook, 2);
            var entry = new Entry(token,ledger,primary);
            checkpoint(hook, 3);
            var accepted = new Accepted(token);
            checkpoint(hook, 4);
            if (!ledger.issue(path,0)) throw new IllegalStateException("fresh occurrence rejected");
            checkpoint(hook, 5);
            // Complete all potentially allocating result construction before publication.
            entries[i] = entry;
            issued = next;
            return accepted;
        }
        return exhausted(Refusal.CAPACITY, EmergencyReason.CAPACITY, origin);
    }
    private Entry resolve(String expectedPath, Token token) {
        if (!path.equals(expectedPath) || token == null || token.slot < 0 || token.slot >= entries.length) return null;
        Entry entry = entries[token.slot];
        return entry != null && entry.token() == token ? entry : null;
    }
    /** Exact originating primary, if retained; null for root or invalid token. */
    public Token primary(String expectedPath, Token token) {
        Entry e = resolve(expectedPath,token);
        return e == null ? null : e.primary();
    }
    public Origin origin(String expectedPath, Token token) {
        Entry e = resolve(expectedPath,token);
        return e == null ? null : e.ledger().origin(0);
    }
    public State state(String expectedPath, Token token) {
        Entry e = resolve(expectedPath,token);
        return e == null ? null : e.ledger().state(0);
    }
    public Channel effectiveChannel(String expectedPath, Token token) {
        Entry e = resolve(expectedPath,token);
        return e == null ? null : e.ledger().effectiveChannel(0);
    }
    public boolean trap(String expectedPath, Token token) {
        if (locked()) return false;
        Entry e = resolve(expectedPath,token);
        return e != null && e.ledger().trap(path,0);
    }
    public boolean claim(String expectedPath, Token token, Channel channel, Key handler, int site) {
        if (locked()) return false;
        Entry e = resolve(expectedPath,token);
        return e != null && e.ledger().claim(path,0,channel,handler,site);
    }
    public boolean discharge(String expectedPath, Token token, Key handler, int site, Disposition disposition) {
        if (locked()) return false;
        Entry e = resolve(expectedPath,token);
        return e != null && e.ledger().discharge(path,0,handler,site,disposition);
    }
    /** Retain primary provenance until all direct dependents retire; nested links
     * enforce child-before-parent retirement transitively. No implicit discharge. */
    public boolean retire(String expectedPath, Token token) {
        if (locked()) return false;
        Entry e = resolve(expectedPath,token);
        if (e == null || e.ledger().state(0) != State.DISCHARGED) return false;
        for (Entry child : entries) if (child != null && child.primary() == token) return false;
        entries[token.slot] = null;
        return true;
    }
    public int outstanding() {
        int count = 0;
        for (Entry e : entries) if (e != null) count += e.ledger().outstanding();
        return count;
    }
    public long issued() { return issued; }
}
