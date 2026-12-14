package dev.oreslang.compiler;

import java.util.List;
import java.util.Objects;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;

/** Single-threaded, one-occurrence-per-slot structural reference. Neither
 * a match nor a supplied disposition authenticates compiler/runtime evidence. */
public final class NominalClaimLedgerV1 {
    public enum Channel { THROW, RAISE, ERR }
    public enum State { FRESH, PENDING, CLAIMED, DISCHARGED }
    public enum Disposition { RECOVERED, ERROR_RESPONSE, DISMISSED }
    public record Origin(Channel channel, Key payload, Payload mode) {
        public Origin { Objects.requireNonNull(channel); Objects.requireNonNull(payload); Objects.requireNonNull(mode); }
    }
    private record Claim(Key handler, int site) {}
    private final Snapshot snapshot;
    private final String path;
    private final List<Origin> origins;
    private final State[] states;
    private final boolean[] converted;
    private final Claim[] claims;
    private final Disposition[] dispositions;

    public NominalClaimLedgerV1(Snapshot snapshot, String path, List<Origin> origins) {
        this.snapshot = Objects.requireNonNull(snapshot);
        if (path == null || !path.matches("[0-9a-f]{64}") || origins.size() > 4)
            throw new IllegalArgumentException("invalid ledger binding or budget");
        this.path = path;
        this.origins = List.copyOf(origins);
        if (this.origins.size() > 4) throw new IllegalArgumentException("origin budget");
        for (Origin origin : this.origins)
            if (!snapshot.key(origin.payload().ordinal()).equals(origin.payload()))
                throw new IllegalArgumentException("foreign origin");
        states = new State[this.origins.size()];
        java.util.Arrays.fill(states, State.FRESH);
        converted = new boolean[this.origins.size()];
        claims = new Claim[this.origins.size()];
        dispositions = new Disposition[this.origins.size()];
    }
    private boolean local(String expectedPath, int slot) {
        return path.equals(expectedPath) && slot >= 0 && slot < states.length;
    }
    public State state(int slot) { return states[slot]; }
    public Origin origin(int slot) { return origins.get(slot); }
    public boolean converted(int slot) { return converted[slot]; }
    public Channel effectiveChannel(int slot) {
        return converted[slot] ? Channel.ERR : origins.get(slot).channel();
    }
    /** Ordinary trap converts only a pending Throw, exactly once. The original
     * origin and outstanding obligation remain unchanged. */
    public boolean trap(String expectedPath, int slot) {
        if (!local(expectedPath,slot) || states[slot] != State.PENDING
                || origins.get(slot).channel() != Channel.THROW || converted[slot]) return false;
        converted[slot] = true;
        return true;
    }
    public Disposition disposition(int slot) { return dispositions[slot]; }
    public int outstanding() {
        int count = 0;
        for (State s : states) if (s == State.PENDING || s == State.CLAIMED) count++;
        return count;
    }
    public boolean issue(String expectedPath, int slot) {
        if (!local(expectedPath,slot) || states[slot] != State.FRESH) return false;
        states[slot] = State.PENDING;
        return true;
    }
    public boolean claim(String expectedPath, int slot, Channel channel, Key handler, int site) {
        if (!local(expectedPath,slot) || states[slot] != State.PENDING || site < 0 || site >= 4096) return false;
        Origin origin = origins.get(slot);
        if (channel != effectiveChannel(slot) || snapshot.match(snapshot.digest(),origin.payload(),origin.mode(),handler) != Evidence.YES)
            return false;
        claims[slot] = new Claim(handler,site);
        states[slot] = State.CLAIMED;
        return true;
    }
    /** A separate explicit modeled disposition, never inferred from a claim.
     * This only validates local bookkeeping, not whether recovery really occurred. */
    public boolean discharge(String expectedPath, int slot, Key handler, int site, Disposition disposition) {
        if (!local(expectedPath,slot) || states[slot] != State.CLAIMED || disposition == null
                || !claims[slot].equals(new Claim(handler,site))) return false;
        dispositions[slot] = disposition;
        states[slot] = State.DISCHARGED;
        return true;
    }
}
