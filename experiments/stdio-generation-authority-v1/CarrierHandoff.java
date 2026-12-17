// Serialized reference. Trusted host establishes physical quiescence.
public final class CarrierHandoff {
    private long serial, carrier;
    private boolean live = true, waiting, retired, settled;
    long enter() {
        if (!live || waiting || carrier != 0 || serial == -1L) return 0;
        return carrier = ++serial;
    }
    boolean park(long token) {
        if (!live || waiting || token == 0 || carrier != token || serial == -1L) return false;
        waiting = true; retired = false; settled = false; return true;
    }
    boolean complete() {
        if (!live || !waiting || settled) return false;
        settled = true; return true;
    }
    boolean retire(long token) {
        if (!waiting || retired || token == 0 || carrier != token) return false;
        carrier = 0; retired = true;
        if (!live) waiting = false;
        return true;
    }
    long dispatch() {
        if (!live || !waiting || !retired || !settled || carrier != 0 || serial == -1L) return 0;
        carrier = ++serial; waiting = false; return carrier;
    }
    boolean exit(long token) {
        if (waiting || token == 0 || carrier != token) return false;
        carrier = 0; return true;
    }
    void revoke() { live = false; if (retired) waiting = false; }
    boolean reclaimable() { return !live && !waiting && carrier == 0; }
    static void check(boolean b) { if (!b) throw new AssertionError(); }
    public static void main(String[] args) {
        for (int i = 0; i < 100000; i++) {
            var a = new CarrierHandoff(); long old = a.enter();
            check(old != 0 && a.park(old)); check(a.enter() == 0 && !a.exit(old));
            check(!a.retire(old + 1)); check(a.dispatch() == 0);
            if ((i & 1) == 0) { check(a.complete()); check(a.dispatch() == 0); check(a.retire(old)); }
            else { check(a.retire(old)); check(a.dispatch() == 0); check(a.complete()); }
            check(a.enter() == 0 && !a.retire(old));
            long next = a.dispatch(); check(next != 0 && next != old && a.dispatch() == 0);
            check(!a.exit(old)); a.revoke(); check(!a.reclaimable());
            check(a.exit(next) && a.reclaimable());
            var b = new CarrierHandoff(); long token = b.enter(); check(b.park(token));
            b.revoke(); check(!b.reclaimable() && b.dispatch() == 0 && !b.complete());
            check(b.retire(token) && b.reclaimable());
        }
        var a = new CarrierHandoff(); a.serial = -2L; long token = a.enter();
        check(token == -1L && !a.park(token) && a.exit(token) && a.enter() == 0);
        System.out.println("HANDOFF_PASS rounds=100000 dispatches=100000 abandonments=100000 exhaustion=PASS");
    }
}
