// Serialized host reference; not a guest ABI or production frame allocator.
public final class GenerationAuthority {
    private static final byte FREE = 0, LIVE = 1, REVOKED = 2;
    private final byte[] phase;
    private final long[] generation, waitSerial, held;
    public GenerationAuthority(int slots) {
        if (slots < 1 || slots > 65536) throw new IllegalArgumentException("slots");
        phase = new byte[slots]; generation = new long[slots];
        waitSerial = new long[slots]; held = new long[slots];
    }
    private boolean valid(int slot) { return slot >= 0 && slot < phase.length; }
    // Zero is failure; unsigned 64-bit generations never wrap or repeat.
    public long start(int slot) {
        if (!valid(slot) || phase[slot] != FREE || generation[slot] == -1L) return 0;
        phase[slot] = LIVE; waitSerial[slot] = 0; return ++generation[slot];
    }
    public boolean live(int slot, long gen) {
        return valid(slot) && phase[slot] == LIVE && generation[slot] == gen;
    }
    public long reserve(int slot, long gen) {
        if (!live(slot, gen) || held[slot] != 0 || waitSerial[slot] == -1L) return 0;
        held[slot] = ++waitSerial[slot]; return held[slot];
    }
    public boolean revoke(int slot, long gen) {
        if (!live(slot, gen)) return false;
        phase[slot] = REVOKED; return true;
    }
    // Trusted caller has established dispatch ownership or carrier retirement.
    public boolean release(int slot, long gen, long wait) {
        if (!valid(slot) || phase[slot] == FREE || generation[slot] != gen ||
            wait == 0 || held[slot] != wait) return false;
        held[slot] = 0; return true;
    }
    // Full physical quiescence is supplied by the trusted supervisor.
    public boolean reclaim(int slot, long gen, boolean quiesced) {
        if (!valid(slot) || phase[slot] != REVOKED || generation[slot] != gen ||
            !quiesced || held[slot] != 0) return false;
        phase[slot] = FREE; return true;
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        var a = new GenerationAuthority(2);
        long other = a.start(1);
        long oldGen = 0, oldWait = 0;
        for (int i = 0; i < 100000; i++) {
            long gen = a.start(0); check(gen != 0 && gen != oldGen);
            check(!a.live(0, oldGen)); check(a.reserve(0, oldGen) == 0);
            long first = a.reserve(0, gen); check(first != 0);
            check(a.reserve(0, gen) == 0); check(a.release(0, gen, first));
            long second = a.reserve(0, gen); check(second != first);
            check(!a.release(0, gen, first)); check(!a.release(0, oldGen, oldWait));
            check(a.revoke(0, gen)); check(!a.live(0, gen));
            check(a.reserve(0, gen) == 0); check(a.start(0) == 0);
            check(!a.reclaim(0, gen, true)); check(a.release(0, gen, second));
            check(!a.release(0, gen, second)); check(!a.reclaim(0, gen, false));
            check(a.reclaim(0, gen, true)); check(a.live(1, other));
            oldGen = gen; oldWait = second;
        }
        a.generation[0] = Long.MAX_VALUE;
        long negative = a.start(0); check(negative == Long.MIN_VALUE);
        check(a.revoke(0, negative) && a.reclaim(0, negative, true));
        a.generation[0] = -2L;
        long last = a.start(0); check(last == -1L);
        a.waitSerial[0] = -2L; long lastWait = a.reserve(0, last); check(lastWait == -1L);
        check(a.release(0, last, lastWait)); check(a.reserve(0, last) == 0);
        check(a.revoke(0, last) && a.reclaim(0, last, true)); check(a.start(0) == 0);
        System.out.println("GENERATION_PASS rounds=100000 reservations=200000 stale_wait_denials=200000 reclamation_denials=200000 saturation=PASS unsigned_boundary=PASS");
    }
}
