package dev.oreslang.runtime;

/** Context-local, deny-by-default host port; no guest-facing API or direct I/O. */
final class DebugRootPort {
    private final boolean contextAllowed;
    private volatile DebugScalarTap tap;
    private boolean closed;

    DebugRootPort(boolean contextAllowed) { this.contextAllowed = contextAllowed; }

    // Trusted host provisioning; a closed port cannot be reopened.
    synchronized boolean enable(boolean rootTurn, int capacity) {
        if (!contextAllowed || !rootTurn || closed || tap != null) return false;
        tap = new DebugScalarTap(capacity);
        return true;
    }

    long integer(boolean rootTurn, DebugScalarRecord.Site site, long value) {
        DebugScalarTap current = tap;
        return contextAllowed && rootTurn && current != null ? current.integer(site, value) : value;
    }

    boolean bool(boolean rootTurn, DebugScalarRecord.Site site, boolean value) {
        DebugScalarTap current = tap;
        return contextAllowed && rootTurn && current != null ? current.bool(site, value) : value;
    }

    void location(boolean rootTurn, DebugScalarRecord.Site site) {
        DebugScalarTap current = tap;
        if (contextAllowed && rootTurn && current != null) current.location(site);
    }

    byte[] poll(boolean rootTurn) {
        DebugScalarTap current = tap;
        return contextAllowed && rootTurn && current != null ? current.poll() : null;
    }

    // Revoke before context retirement. In-flight admissions race with the
    // tap's revocation lock; queued records are discarded before close returns.
    synchronized void close() {
        closed = true;
        DebugScalarTap current = tap;
        if (current != null) current.revoke();
        tap = null;
    }
}
