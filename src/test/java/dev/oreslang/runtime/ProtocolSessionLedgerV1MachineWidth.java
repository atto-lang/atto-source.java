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
    public static void main(String[] args) throws ReflectiveOperationException {
        issuance(); ordinal(); generation();
        System.out.println("PASS machine-width boundaries=3 HOST_ONLY seeded counter projections");
    }
}
