// Serialized host reference; caller authenticates identity and physical quiescence.
import java.util.concurrent.atomic.AtomicLong;

public final class GenerationAuthority {
    private static final byte FREE = 0, LIVE = 1, REVOKED = 2;
    // Unique within this loaded class, not across processes or class loaders.
    private static final AtomicLong NEXT_DOMAIN = new AtomicLong();
    private final long domain;
    private final byte[] phase;
    private final long[] generation, waitSerial, held;
    private static long allocateDomain(AtomicLong source) {
        for (;;) {
            long old = source.get();
            if (old == -1L) throw new IllegalStateException("authority IDs exhausted");
            if (source.compareAndSet(old, old + 1)) return old + 1;
        }
    }
    public GenerationAuthority(int slots) {
        if (slots < 1 || slots > 65536) throw new IllegalArgumentException("slots");
        domain = allocateDomain(NEXT_DOMAIN);
        phase = new byte[slots]; generation = new long[slots];
        waitSerial = new long[slots]; held = new long[slots];
    }
    public long domain() { return domain; }
    private boolean valid(int slot) { return slot >= 0 && slot < phase.length; }
    // Trusted host operation. Zero is failure; unsigned serials never wrap.
    public long start(int slot) {
        if (!valid(slot) || phase[slot] != FREE || generation[slot] == -1L) return 0;
        phase[slot] = LIVE; waitSerial[slot] = 0; return ++generation[slot];
    }
    public boolean live(long id, int slot, long gen) {
        return id == domain && valid(slot) && phase[slot] == LIVE && generation[slot] == gen;
    }
    public long reserve(long id, int slot, long gen) {
        if (!live(id, slot, gen) || held[slot] != 0 || waitSerial[slot] == -1L) return 0;
        held[slot] = ++waitSerial[slot]; return held[slot];
    }
    public boolean revoke(long id, int slot, long gen) {
        if (!live(id, slot, gen)) return false;
        phase[slot] = REVOKED; return true;
    }
    // Trusted caller has established dispatch ownership or carrier retirement.
    public boolean release(long id, int slot, long gen, long wait) {
        if (id != domain || !valid(slot) || phase[slot] == FREE || generation[slot] != gen ||
            wait == 0 || held[slot] != wait) return false;
        held[slot] = 0; return true;
    }
    public boolean reclaim(long id, int slot, long gen, boolean quiesced) {
        if (id != domain || !valid(slot) || phase[slot] != REVOKED || generation[slot] != gen ||
            !quiesced || held[slot] != 0) return false;
        phase[slot] = FREE; return true;
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        var a = new GenerationAuthority(2); var b = new GenerationAuthority(1);
        long id = a.domain(), foreign = b.domain(); check(id != foreign);
        long other = a.start(1), oldGen = 0, oldWait = 0;
        for (int i = 0; i < 100000; i++) {
            long gen = a.start(0), peer = b.start(0); check(gen == peer && gen != oldGen);
            check(!a.live(id, 0, oldGen)); check(a.reserve(id, 0, oldGen) == 0);
            long first = a.reserve(id, 0, gen); check(first != 0);
            check(a.reserve(id, 0, gen) == 0); check(a.release(id, 0, gen, first));
            long second = a.reserve(id, 0, gen); check(second != first);
            long p1 = b.reserve(foreign, 0, peer); check(p1 == first && b.release(foreign, 0, peer, p1));
            long p2 = b.reserve(foreign, 0, peer); check(p2 == second);
            check(!a.live(foreign, 0, peer)); check(a.reserve(foreign, 0, peer) == 0);
            check(!a.revoke(foreign, 0, peer)); check(!a.release(foreign, 0, peer, p2));
            check(!b.release(id, 0, gen, second));
            check(!a.release(id, 0, gen, first)); check(!a.release(id, 0, oldGen, oldWait));
            check(a.revoke(id, 0, gen)); check(!a.live(id, 0, gen));
            check(a.reserve(id, 0, gen) == 0); check(a.start(0) == 0);
            check(!a.reclaim(id, 0, gen, true)); check(a.release(id, 0, gen, second));
            check(!a.release(id, 0, gen, second)); check(!a.reclaim(id, 0, gen, false));
            check(!a.reclaim(foreign, 0, peer, true));
            check(a.reclaim(id, 0, gen, true)); check(a.live(id, 1, other));
            check(b.revoke(foreign, 0, peer) && b.release(foreign, 0, peer, p2) && b.reclaim(foreign, 0, peer, true));
            oldGen = gen; oldWait = second;
        }
        a.generation[0] = Long.MAX_VALUE;
        long negative = a.start(0); check(negative == Long.MIN_VALUE);
        check(a.revoke(id, 0, negative) && a.reclaim(id, 0, negative, true));
        a.generation[0] = -2L;
        long last = a.start(0); check(last == -1L);
        a.waitSerial[0] = -2L; long lastWait = a.reserve(id, 0, last); check(lastWait == -1L);
        check(a.release(id, 0, last, lastWait)); check(a.reserve(id, 0, last) == 0);
        check(a.revoke(id, 0, last) && a.reclaim(id, 0, last, true)); check(a.start(0) == 0);
        var counter = new AtomicLong(-2L); check(allocateDomain(counter) == -1L);
        try { allocateDomain(counter); throw new AssertionError("wrapped domain"); }
        catch (IllegalStateException expected) { check(counter.get() == -1L); }
        System.out.println("DOMAIN_PASS paired_rounds=100000 cross_domain_denials=600000 reservations=400000 exhaustion=PASS");
    }
}
