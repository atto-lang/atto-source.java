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

    public NominalOccurrenceLedgerV1(Snapshot snapshot, String path, int capacity, long sequenceLimit) {
        this.snapshot = Objects.requireNonNull(snapshot);
        if (path == null || !path.matches("[0-9a-f]{64}") || capacity < 1 || capacity > 4
                || sequenceLimit < 1) throw new IllegalArgumentException("invalid occurrence ledger bounds");
        this.path = path;
        this.entries = new Entry[capacity];
        this.sequenceLimit = sequenceLimit;
    }
    public enum Refusal { INVALID_PATH, INVALID_PRIMARY, PRIMARY_NOT_LIVE, INVALID_ORIGIN, CAPACITY, SEQUENCE_EXHAUSTED }
    public sealed interface Admission permits Accepted, Unadmitted {}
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
        return issueInternal(expectedPath, origin, null);
    }
    /** A cleanup failure is a distinct occurrence linked to an already-live primary.
     * Refusal returns the original nominal origin and leaves all existing claims unchanged. */
    public Admission tryIssueCleanup(String expectedPath, Token primary, Origin origin) {
        if (!path.equals(expectedPath)) return new Unadmitted(Refusal.INVALID_PATH, origin);
        Entry e = resolve(expectedPath, primary);
        if (e == null) return new Unadmitted(Refusal.INVALID_PRIMARY, origin);
        if (e.ledger().outstanding() != 1) return new Unadmitted(Refusal.PRIMARY_NOT_LIVE, origin);
        return issueInternal(expectedPath, origin, primary);
    }
    private boolean validOrigin(Origin origin) {
        if (origin == null || !snapshot.digest().equals(origin.payload().snapshot())) return false;
        try {
            return snapshot.key(origin.payload().ordinal()).equals(origin.payload());
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
    private Admission issueInternal(String expectedPath, Origin origin, Token primary) {
        if (!path.equals(expectedPath)) return new Unadmitted(Refusal.INVALID_PATH, origin);
        if (!validOrigin(origin)) return new Unadmitted(Refusal.INVALID_ORIGIN, origin);
        if (issued == sequenceLimit) return new Unadmitted(Refusal.SEQUENCE_EXHAUSTED, origin);
        for (int i = 0; i < entries.length; i++) {
            if (entries[i] != null) continue;
            long next = issued + 1; // issued < sequenceLimit <= Long.MAX_VALUE
            var ledger = new NominalClaimLedgerV1(snapshot,path,List.of(origin));
            var token = new Token(i,next);
            var entry = new Entry(token,ledger,primary);
            var accepted = new Accepted(token);
            if (!ledger.issue(path,0)) throw new IllegalStateException("fresh occurrence rejected");
            // Complete all potentially allocating result construction before publication.
            entries[i] = entry;
            issued = next;
            return accepted;
        }
        return new Unadmitted(Refusal.CAPACITY, origin);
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
        Entry e = resolve(expectedPath,token);
        return e != null && e.ledger().trap(path,0);
    }
    public boolean claim(String expectedPath, Token token, Channel channel, Key handler, int site) {
        Entry e = resolve(expectedPath,token);
        return e != null && e.ledger().claim(path,0,channel,handler,site);
    }
    public boolean discharge(String expectedPath, Token token, Key handler, int site, Disposition disposition) {
        Entry e = resolve(expectedPath,token);
        return e != null && e.ledger().discharge(path,0,handler,site,disposition);
    }
    /** Retain primary provenance until all direct dependents retire; nested links
     * enforce child-before-parent retirement transitively. No implicit discharge. */
    public boolean retire(String expectedPath, Token token) {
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
