package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Observed host ledger histories; one session, no scheduler or physical cleanup proof. */
final class ProtocolSessionLedgerV1LifecycleHistory {
    private enum Op { PREPARE, ADMIT, COMMIT, REPLY, WRONG_REPLY, CANCEL, COMPLETE }
    private record Event(Op op, int start, int end, String result) { }
    private record Step(int phase, String result) { }
    // 0 initial owner, 1 prepared, 2 admitted, 3 committed, 4 terminal owner, 5 removed.
    private static Step step(int p, Op op) {
        return switch (op) {
            case PREPARE -> p == 0 ? new Step(1,"yes") : new Step(p,"no");
            case ADMIT -> p == 1 ? new Step(2,"yes") : new Step(p,"no");
            case COMMIT -> p == 2 ? new Step(3,"yes") : new Step(p,"no");
            case REPLY -> p == 3 ? new Step(4,"End") : new Step(p,"no");
            case WRONG_REPLY -> new Step(p,"no");
            case CANCEL -> switch (p) {
                case 1 -> new Step(5,"NOT_ADMITTED");
                case 2 -> new Step(5,"OUTCOME_UNKNOWN");
                case 3 -> new Step(5,"COMMITTED");
                default -> new Step(p,"REJECTED");
            };
            case COMPLETE -> p == 4 ? new Step(5,"yes") : new Step(p,"no");
        };
    }
    private static boolean search(List<Event> h, int p, int used) {
        if (used == (1 << h.size()) - 1) return true;
        for (int i=0;i<h.size();i++) {
            if ((used & (1 << i)) != 0) continue;
            Event e = h.get(i);
            boolean ready = true;
            for (int j=0;j<h.size();j++)
                if ((used & (1 << j)) == 0 && h.get(j).end() < e.start()) ready = false;
            if (!ready) continue;
            Step s = step(p,e.op());
            if (s.result().equals(e.result()) && search(h,s.phase(),used | (1 << i))) return true;
        }
        return false;
    }
    private static boolean accepts(List<Event> h) { return search(h,0,0); }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static String yes(boolean b) { return b ? "yes" : "no"; }
    private static final class Run {
        final ProtocolSessionLedgerV1 l = new ProtocolSessionLedgerV1("Start","End",1,8,
                new ProtocolSessionLedgerV1.Rule("Start","go","End",String.class));
        final ProtocolSessionLedgerV1.Handle owner = l.open().orElseThrow();
        final AtomicReference<ProtocolSessionLedgerV1.Pending> pending = new AtomicReference<>();
        final AtomicReference<ProtocolSessionLedgerV1.Handle> terminal = new AtomicReference<>();
        final AtomicInteger clock = new AtomicInteger();
        Event call(Op op) {
            int start = clock.getAndIncrement();
            String result = switch (op) {
                case PREPARE -> {
                    var x = l.prepare(owner,"go").orElse(null);
                    if (x != null) pending.set(x);
                    yield yes(x != null);
                }
                case ADMIT -> yes(l.admit(pending.get()));
                case COMMIT -> yes(l.commit(pending.get()));
                case CANCEL -> l.cancelOutcome(pending.get()).name();
                case WRONG_REPLY -> l.reply(pending.get(),42).map(ProtocolSessionLedgerV1.Handle::state).orElse("no");
                case REPLY -> {
                    var x = l.reply(pending.get(),"ok").orElse(null);
                    if (x != null) terminal.set(x);
                    yield x == null ? "no" : x.state();
                }
                case COMPLETE -> yes(l.complete(terminal.get()));
            };
            return new Event(op,start,clock.getAndIncrement(),result);
        }
    }
    private static void sample(int prefix, Op a, Op b, Op c) throws InterruptedException {
        Run r = new Run(); var h = new ArrayList<Event>();
        if (prefix >= 1) h.add(r.call(Op.PREPARE));
        if (prefix >= 2) h.add(r.call(Op.ADMIT));
        if (prefix >= 3) h.add(r.call(Op.COMMIT));
        Op[] ops = {a,b,c}; Event[] events = new Event[3];
        var gate = new CountDownLatch(3); var failure = new AtomicReference<Throwable>();
        Thread[] threads = new Thread[3];
        for (int i=0;i<3;i++) {
            final int j=i;
            threads[i] = new Thread(() -> {
                try { gate.countDown(); gate.await(); events[j]=r.call(ops[j]); }
                catch (Throwable t) { failure.compareAndSet(null,t); }
            });
            threads[i].start();
        }
        for (Thread t:threads) t.join();
        if (failure.get()!=null) throw new AssertionError(failure.get());
        h.addAll(List.of(events));
        // Probe remaining authority with ordered calls, including stale attempts.
        for (Op op: Op.values()) h.add(r.call(op));
        h.add(r.call(Op.COMPLETE)); h.add(r.call(Op.CANCEL));
        if (!accepts(h)) throw new AssertionError(h.toString());
    }
    private static void controls() {
        Event p=new Event(Op.PREPARE,0,1,"yes"), a=new Event(Op.ADMIT,2,3,"yes");
        Event c=new Event(Op.COMMIT,4,5,"yes"), r=new Event(Op.REPLY,6,7,"End");
        check(!accepts(List.of(p,c)));
        check(!accepts(List.of(p,a,c,new Event(Op.COMMIT,6,7,"yes"))));
        check(!accepts(List.of(p,a,c,new Event(Op.CANCEL,6,7,"NOT_ADMITTED"))));
        check(!accepts(List.of(p,a,c,r,new Event(Op.REPLY,8,9,"End"))));
        check(!accepts(List.of(p,a,c,new Event(Op.WRONG_REPLY,6,7,"End"))));
        check(!accepts(List.of(p,a,c,r,new Event(Op.COMPLETE,8,9,"yes"),new Event(Op.COMPLETE,10,11,"yes"))));
        check(accepts(List.of(p,a,c,r,new Event(Op.COMPLETE,8,9,"yes"))));
    }
    public static void main(String[] args) throws InterruptedException {
        controls(); int histories=0;
        // Fixed authority before the race: no wrapper-publication ambiguity.
        for (int prefix=1;prefix<=3;prefix++)
            for (Op a:Op.values()) for (Op b:Op.values()) for (Op c:Op.values()) {
                if (a==Op.COMPLETE || b==Op.COMPLETE || c==Op.COMPLETE) continue;
                sample(prefix,a,b,c); histories++;
            }
        // Competing prepares on the same initial owner, with no dependent in-race calls.
        for (int i=0;i<100;i++) { sample(0,Op.PREPARE,Op.PREPARE,Op.PREPARE); histories++; }
        check(histories==748);
        System.out.println("PASS lifecycle histories=748 negative=6 positive=1 HOST_ONLY");
    }
}
