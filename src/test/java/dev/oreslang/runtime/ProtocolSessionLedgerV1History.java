package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Bounded complete histories over open, abort and restart; not a scheduler proof. */
final class ProtocolSessionLedgerV1History {
    private enum Kind { OPEN, ABORT, RESTART }
    private record Event(Kind kind, int id, int start, int end, boolean ok) { }
    private record State(int generation, int issued, int live, boolean retired) { }
    private static void check(boolean b) { if (!b) throw new AssertionError("history invariant"); }
    private static boolean search(List<Event> events, int cap, int limit, State s, int done) {
        if (done == (1 << events.size()) - 1) return true;
        for (int i = 0; i < events.size(); i++) {
            if ((done & (1 << i)) != 0) continue;
            var e = events.get(i);
            boolean ready = true;
            for (int j = 0; j < events.size(); j++) {
                if ((done & (1 << j)) == 0 && events.get(j).end() < e.start()) ready = false;
            }
            if (!ready) continue;
            int bit = 1 << e.id();
            boolean ok;
            State next = s;
            switch (e.kind()) {
                case OPEN -> {
                    ok = !s.retired() && Integer.bitCount(s.live()) < cap && s.issued() < limit;
                    if (ok) next = new State(s.generation(), s.issued()+1, s.live() | bit, false);
                }
                case ABORT -> {
                    ok = (s.live() & bit) != 0;
                    if (ok) next = new State(s.generation(), s.issued(), s.live() & ~bit, false);
                }
                case RESTART -> {
                    ok = !s.retired() && s.generation() < limit;
                    next = ok ? new State(s.generation()+1, 0, 0, false)
                              : new State(s.generation(), s.issued(), 0, true);
                }
                default -> throw new AssertionError();
            }
            if (ok == e.ok() && search(events, cap, limit, next, done | (1 << i))) return true;
        }
        return false;
    }
    private static boolean accepts(List<Event> events, int cap, int limit) {
        check(events.size() <= 20);
        return search(events, cap, limit, new State(1,0,0,false), 0);
    }
    private static void controls() {
        // An abort completed before a later open cannot refer to that fresh handle.
        check(!accepts(List.of(new Event(Kind.ABORT,1,0,1,true),new Event(Kind.OPEN,1,2,3,true)),1,2));
        check(!accepts(List.of(new Event(Kind.OPEN,1,0,2,true),new Event(Kind.OPEN,2,1,3,true)),1,2));
        check(!accepts(List.of(new Event(Kind.OPEN,1,0,1,true),new Event(Kind.RESTART,0,2,3,true),
            new Event(Kind.ABORT,1,4,5,true)),1,2));
        check(accepts(List.of(new Event(Kind.OPEN,1,0,1,true),new Event(Kind.OPEN,2,2,5,false),
            new Event(Kind.ABORT,1,3,4,true)),1,2));
        check(accepts(List.of(new Event(Kind.OPEN,1,0,1,true),new Event(Kind.OPEN,2,2,5,true),
            new Event(Kind.ABORT,1,3,4,true)),1,2));
    }
    private static void sample(int cap, int limit, boolean restart) throws InterruptedException {
        var l = new ProtocolSessionLedgerV1("Start", "End", cap, limit);
        var clock = new AtomicInteger();
        var handles = new ProtocolSessionLedgerV1.Handle[12];
        var history = new Event[20];
        java.util.function.BiConsumer<Integer,Integer> open = (index,id) -> {
            int start = clock.getAndIncrement();
            handles[id] = l.open().orElse(null);
            history[index] = new Event(Kind.OPEN,id,start,clock.getAndIncrement(),handles[id]!=null);
        };
        java.util.function.BiConsumer<Integer,Integer> abort = (index,id) -> {
            int start = clock.getAndIncrement();
            boolean ok = l.abort(handles[id]);
            history[index] = new Event(Kind.ABORT,id,start,clock.getAndIncrement(),ok);
        };
        open.accept(0,1);
        var gate = new CountDownLatch(3);
        var failure = new AtomicReference<Throwable>();
        var workers = new Thread[3];
        Runnable[] actions = {() -> open.accept(1,2), () -> open.accept(2,3), () -> {
            if (restart) {
                int start = clock.getAndIncrement(); boolean ok = l.restart();
                history[3] = new Event(Kind.RESTART,0,start,clock.getAndIncrement(),ok);
            } else abort.accept(3,1);
        }};
        for (int i=0;i<3;i++) {
            var action = actions[i];
            workers[i] = new Thread(() -> {
                try { gate.countDown(); gate.await(); action.run(); }
                catch (Throwable t) { failure.compareAndSet(null,t); }
            });
            workers[i].start();
        }
        for (var worker:workers) worker.join();
        if (failure.get()!=null) throw new AssertionError(failure.get());
        for (int id=1;id<=3;id++) abort.accept(3+id,id);
        // Probe residual budget after concurrent operations, including denied opens.
        int index=7;
        for (int id=4;id<=4+limit;id++) {
            open.accept(index++,id); abort.accept(index++,id);
        }
        var events = new ArrayList<Event>();
        for (int i=0;i<index;i++) events.add(history[i]);
        if (!accepts(events,cap,limit)) throw new AssertionError(events.toString());
    }
    public static void main(String[] args) throws InterruptedException {
        controls(); int cases=0;
        for (int cap=1;cap<=3;cap++) for (int limit=1;limit<=4;limit++)
            for (boolean restart:new boolean[]{false,true}) for (int n=0;n<25;n++) {
                sample(cap,limit,restart); cases++;
            }
        check(cases==600);
        System.out.println("PASS bounded histories=600 controls=5 HOST_ONLY");
    }
}
