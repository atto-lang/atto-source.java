package dev.oreslang.runtime;

import java.lang.reflect.Field;
import java.util.Map;

/** Host-only boundary test. Seed reachable counter projections before executing real transitions. */
final class ProtocolSessionLedgerV1MachineWidth {
    private record Read() { }
    private static final long MAX = Long.MAX_VALUE;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("machine-width retirement invariant");
    }
    private static ProtocolSessionLedgerV1 ledger() {
        return new ProtocolSessionLedgerV1("Start", "End", 1, MAX,
                new ProtocolSessionLedgerV1.Rule("Start", "Read", "Start", Read.class));
    }
    private static Field field(Object target, String name) throws ReflectiveOperationException {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
    private static long read(Object target, String name) throws ReflectiveOperationException {
        return field(target, name).getLong(target);
    }
    private static void seed(Object target, String name, long value) throws ReflectiveOperationException {
        field(target, name).setLong(target, value);
    }
    private static void issuance() throws ReflectiveOperationException {
        var l = ledger();
        seed(l, "lastSession", MAX - 1);
        var h = l.open().orElseThrow();
        check(read(h, "session") == MAX && l.open().isEmpty());
        check(l.abort(h) && l.open().isEmpty() && !l.abort(h));
        check(read(l, "lastSession") == MAX);
    }
    private static void ordinal() throws ReflectiveOperationException {
        var l = ledger(); var h = l.open().orElseThrow();
        var slots = (Map<?, ?>) field(l, "slots").get(l);
        var slot = slots.get(read(h, "session"));
        seed(slot, "ordinal", MAX - 1);
        var p = l.prepare(h, "Read").orElseThrow();
        check(read(p, "ordinal") == MAX && l.admit(p) && l.commit(p));
        var next = l.reply(p, new Read()).orElseThrow();
        check(l.prepare(next, "Wrong").isEmpty() && l.open().isEmpty());
        check(l.prepare(next, "Read").isEmpty() && !l.abort(next));
        check(!l.admit(p) && !l.commit(p) && !l.cancel(p) && l.reply(p, new Read()).isEmpty());
        var fresh = l.open().orElseThrow();
        check(read(fresh, "session") == 2 && l.abort(fresh));
    }
    private static void generation() throws ReflectiveOperationException {
        var l = ledger();
        seed(l, "generation", MAX - 1);
        var h = l.open().orElseThrow(); var p = l.prepare(h, "Read").orElseThrow();
        check(l.restart());
        var fresh = l.open().orElseThrow(); var q = l.prepare(fresh, "Read").orElseThrow();
        check(read(q, "generation") == MAX && read(q, "session") == read(p, "session"));
        check(!l.admit(p) && !l.commit(p) && !l.cancel(p) && l.reply(p, new Read()).isEmpty());
        check(l.admit(q) && l.commit(q));
        check(!l.restart() && !l.restart() && l.open().isEmpty());
        check(l.reply(q, new Read()).isEmpty() && !l.cancel(q));
        check(read(l, "generation") == MAX);
    }
    private static void race(Runnable a, Runnable b) throws InterruptedException {
        var gate = new java.util.concurrent.CountDownLatch(2);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        java.util.function.Consumer<Runnable> run = action -> {
            try { gate.countDown(); gate.await(); action.run(); }
            catch (Throwable t) { failure.compareAndSet(null, t); }
        };
        var left = new Thread(() -> run.accept(a));
        var right = new Thread(() -> run.accept(b));
        left.start(); right.start(); left.join(); right.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
    private static void boundaryRaces() throws ReflectiveOperationException, InterruptedException {
        for (int i = 0; i < 100; i++) {
            var l = ledger();
            seed(l, "lastSession", MAX - 1);
            var a = new java.util.concurrent.atomic.AtomicReference<ProtocolSessionLedgerV1.Handle>();
            var b = new java.util.concurrent.atomic.AtomicReference<ProtocolSessionLedgerV1.Handle>();
            race(() -> a.set(l.open().orElse(null)), () -> b.set(l.open().orElse(null)));
            check((a.get() != null) != (b.get() != null));
            var winner = a.get() != null ? a.get() : b.get();
            check(read(winner, "session") == MAX && l.abort(winner) && l.open().isEmpty());
            var m = ledger(); var h = m.open().orElseThrow();
            var slots = (Map<?, ?>) field(m, "slots").get(m);
            seed(slots.get(read(h, "session")), "ordinal", MAX - 1);
            var p = new java.util.concurrent.atomic.AtomicReference<ProtocolSessionLedgerV1.Pending>();
            var q = new java.util.concurrent.atomic.AtomicReference<ProtocolSessionLedgerV1.Pending>();
            race(() -> p.set(m.prepare(h, "Read").orElse(null)), () -> q.set(m.prepare(h, "Read").orElse(null)));
            check((p.get() != null) != (q.get() != null));
            var ticket = p.get() != null ? p.get() : q.get();
            check(read(ticket, "ordinal") == MAX && m.admit(ticket) && m.commit(ticket));
            var next = m.reply(ticket, new Read()).orElseThrow();
            check(m.prepare(next, "Read").isEmpty() && !m.abort(next));
            check(!m.cancel(ticket) && m.abort(m.open().orElseThrow()));
            var n = ledger();
            seed(n, "generation", MAX - 1);
            var stale = n.prepare(n.open().orElseThrow(), "Read").orElseThrow();
            var r = new java.util.concurrent.atomic.AtomicBoolean();
            var t = new java.util.concurrent.atomic.AtomicBoolean();
            race(() -> r.set(n.restart()), () -> t.set(n.restart()));
            check(r.get() != t.get() && n.open().isEmpty() && !n.restart());
            check(!n.admit(stale) && !n.cancel(stale) && read(n, "generation") == MAX);
        }
        System.out.println("PASS machine-width concurrent boundaries=300 HOST_ONLY");
    }
    public static void main(String[] args) throws ReflectiveOperationException, InterruptedException {
        issuance(); ordinal(); generation(); boundaryRaces();
        System.out.println("PASS machine-width boundaries=3 HOST_ONLY seeded counter projections");
    }
}
