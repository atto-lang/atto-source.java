package dev.oreslang.runtime;

import static dev.oreslang.runtime.AsyncPrimitives.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Standalone runtime probe. Run with -XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC. */
public final class AsyncPrimitiveProbe {
    static void check(boolean condition) { if (!condition) throw new AssertionError(); }
    static void rejects(Class<?> type, Runnable action) {
        try { action.run(); } catch (RuntimeException ex) {
            if (type.isInstance(ex)) return;
            throw ex;
        }
        throw new AssertionError("expected " + type);
    }
    static final class Step implements Branch<Integer> {
        int turns;
        final int value;
        boolean cleaned;
        int discarded, taken;
        Exception ordinaryError;
        public void discard() { check(++discarded == 1 && taken == 0); }
        public Exception takeErrorIfPresent() { return ordinaryError; }
        Step(int value) { this.value = value; }
        public boolean poll(boolean cancel) {
            if (cancel) return cleaned = ++turns >= 2;
            if (value < 0) throw new IllegalArgumentException();
            return ++turns >= value;
        }
        public Integer take() { check(++taken == 1 && discarded == 0); return value; }
    }
    static void pollJoins() throws Exception {
        Step a = new Step(3), b = new Step(1);
        Join<Integer,Integer> j = new Join<>(a,b,false);
        check(!j.poll(false) && !j.poll(false) && j.poll(false));
        check(j.take().equals(new Pair<>(3,1)) && b.turns == 1);
        rejects(IllegalStateException.class, () -> j.poll(false));
        Step slow = new Step(10);
        Join<Integer,Integer> f = new Join<>(new Step(-1),slow,true);
        check(!f.poll(false) && f.poll(false) && slow.cleaned);
        try { f.take(); throw new AssertionError(); } catch (IllegalArgumentException expected) {}
        Step ready = new Step(1), error = new Step(2);
        error.ordinaryError = new Exception("ordinary");
        var attempt = new Join<>(ready,error,true);
        check(!attempt.poll(false) && attempt.poll(false) && ready.discarded == 1);
        try { attempt.take(); throw new AssertionError(); }
        catch (Exception expected) { check(expected == error.ordinaryError); }
        Step normal = new Step(1);
        normal.ordinaryError = new Exception("kept in Result");
        var ordinary = new Join<>(normal,new Step(2),false);
        check(!ordinary.poll(false) && ordinary.poll(false) && ordinary.take().first() == 1);
        Step first = new Step(1), pending = new Step(9);
        var cancelled = new Join<>(first,pending,false);
        check(!cancelled.poll(false) && cancelled.poll(true) && cancelled.poll(true));
        check(first.discarded == 1 && pending.cleaned);
        try { cancelled.take(); throw new AssertionError(); } catch (CancellationException expected) {}
        Step peer = new Step(8);
        var fault = new Join<>(new Step(-1),peer,false);
        check(!fault.poll(false) && fault.poll(false) && peer.cleaned);
        try { fault.take(); throw new AssertionError(); } catch (IllegalArgumentException expected) {}
    }
    static void cells() throws Exception {
        OnceCell<Integer> local = new OnceCell<>();
        rejects(IllegalStateException.class, () -> local.getOrInit(() -> local.getOrInit(() -> 0)));
        check(local.getOrInit(() -> 7) == 7 && local.getOrInit(() -> 9) == 7);
        Object domain = new Object(), owner = new Object();
        AsyncOnceCell<Integer> c = new AsyncOnceCell<>(domain,1);
        Object old = c.enter(domain, owner).token();
        rejects(SecurityException.class, () -> c.enter(new Object(), owner));
        rejects(IllegalStateException.class, () -> c.enter(domain, owner));
        for (int i=0;i<10000;i++) {
            var pending = c.enter(domain,new Object()).receipt();
            check(pending.cancel(false));
        }
        var failed = c.enter(domain,new Object()).receipt();
        rejects(RejectedExecutionException.class, () -> c.enter(domain,new Object()));
        check(c.retired(old,null,new IllegalArgumentException()) && failed.isCompletedExceptionally());
        var next = c.enter(domain,owner);
        check(!c.retired(old,999,null));
        var waiting = c.enter(domain,new Object()).receipt();
        check(c.retired(next.token(),42,null) && waiting.join() == 42);
        check(c.enter(domain,owner).receipt().join() == 42);
        c.invalidate();
        rejects(IllegalStateException.class, () -> c.enter(domain,owner));
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int i=0;i<200;i++) {
                var lock = new OnceLock<Integer>();
                AtomicInteger calls = new AtomicInteger();
                var cell = new AsyncOnceCell<Integer>(domain,2);
                var token = cell.enter(domain,owner).token();
                var race = cell.enter(domain,new Object()).receipt();
                var one = new OneShot<Integer>();
                var receipt = one.receive();
                rejects(IllegalStateException.class, one::receive);
                var start = new CountDownLatch(1);
                Callable<Boolean> contender = () -> {
                    start.await();
                    try { check(lock.tryInit(calls::incrementAndGet) == 1); }
                    catch (RejectedExecutionException busy) {}
                    return one.send(1);
                };
                var x = pool.submit(contender);
                var y = pool.submit(contender);
                var z = pool.submit(() -> { start.await(); return cell.retired(token,42,null); });
                var w = pool.submit(() -> { start.await(); return race.cancel(false); });
                start.countDown();
                check(x.get() != y.get() && receipt.join() == 1 && calls.get() == 1);
                check(z.get() && w.get() == race.isCancelled());
                check(race.isCancelled() || race.join() == 42);
            }
        }
    }
    static void observe() {
        OresFuture<Integer> a = new OresFuture<>(), b = new OresFuture<>();
        var all = OresFutures.<Integer>all(List.of(a,b));
        var race = OresFutures.<Integer>race(List.of(a,b));
        b.completeFromRuntime(2);
        check(race.join() == 2 && a.pendingRuntimeWaiterCount() == 1 && !a.isCancelled());
        a.completeFromRuntime(1);
        check(all.join().equals(List.of(1,2)));
        var bad = OresFuture.failed(new IllegalArgumentException());
        check(OresFutures.<Integer>firstSuccess(List.of(bad,a), e -> false).join() == 1);
        var cancelled = new OresFuture<>();
        cancelled.cancel(false);
        var never = new OresFuture<>();
        var observer = OresFutures.race(List.of(never));
        check(observer.cancel(false) && !never.isDone() && never.pendingRuntimeWaiterCount() == 0);
        var fatal = OresFutures.settle(List.of(never,bad), e -> true, x -> 1);
        check(fatal.isCompletedExceptionally() && never.pendingRuntimeWaiterCount() == 0);
        var states = OresFutures.settle(List.of(bad,cancelled,a), e -> false,
                outcome -> outcome.status().name()).join();
        check(states.equals(List.of("FAILURE","CANCELLED","SUCCESS")));
    }
    static void scheduled(int workers) throws Exception {
        try (var scheduler = new OresScheduler(workers);
             var group = new TaskGroup<Integer>(scheduler,1)) {
            Object domain = new Object();
            var cell = new AsyncOnceCell<Integer>(domain,2);
            var calls = new AtomicInteger();
            var start = new OresFuture<Integer>();
            try (var owned = new TaskGroup<Integer>(scheduler,1)) {
                var waiting = new CountDownLatch(2);
                class Reader implements OresScheduler.Task<Integer> {
                    public OresScheduler.Step<Integer> resume(OresScheduler.Resume event) {
                        if (!event.initial()) {
                            check(event.failure() == null);
                            return OresScheduler.done((Integer)event.value());
                        }
                        var result = cell.initialize(domain,owned,() -> {
                            calls.incrementAndGet();
                            return r -> {
                                rejects(IllegalStateException.class,
                                        () -> cell.enter(domain,OresScheduler.currentTaskDomain()));
                                return r.initial() ? OresScheduler.await(start) : OresScheduler.done(42);
                            };
                        });
                        waiting.countDown();
                        return OresScheduler.await(result);
                    }
                }
                var first = scheduler.start(new Reader());
                var second = scheduler.start(new Reader());
                check(waiting.await(5,TimeUnit.SECONDS));
                start.completeFromRuntime(1);
                check(first.get(5,TimeUnit.SECONDS)==42 && second.get(5,TimeUnit.SECONDS)==42);
                check(calls.get()==1);
                owned.seal().get(5,TimeUnit.SECONDS);
            }
            class Parent implements OresScheduler.Task<Pair<Integer,Integer>> {
                Object identity;
                final Join<Integer,Integer> joined = new Join<>(new Step(3),new Step(2),false);
                public OresScheduler.Step<Pair<Integer,Integer>> resume(OresScheduler.Resume event)
                        throws Exception {
                    if (event.initial()) identity = OresScheduler.currentTaskDomain();
                    check(identity != null && OresScheduler.currentTaskDomain() == identity);
                    return joined.poll(false) ? OresScheduler.done(joined.take()) : OresScheduler.cooperate();
                }
            }
            check(scheduler.start(new Parent()).get(5,TimeUnit.SECONDS).equals(new Pair<>(3,2)));
            var gate = new OresFuture<Integer>();
            group.start(r -> gate.isDone() ? OresScheduler.done(1) : OresScheduler.await(gate));
            rejects(RejectedExecutionException.class, () -> group.start(r -> OresScheduler.done(2)));
            var retired = group.seal();
            check(!retired.isDone());
            gate.completeFromRuntime(1);
            retired.get(5,TimeUnit.SECONDS);
            rejects(IllegalArgumentException.class, () -> SourceOrchestration.mapLimit(
                    scheduler, java.util.Collections.nCopies(65537,1),1,item -> { throw new AssertionError(); }));
            var map = SourceOrchestration.mapLimit(scheduler,List.of(3,2,1),2,
                    item -> r -> OresScheduler.done(item));
            check(map.get(5,TimeUnit.SECONDS).equals(List.of(3,2,1)));
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var pending = SourceOrchestration.mapLimit(scheduler,List.of(1),1,
                    item -> r -> {
                        entered.countDown();
                        // Test-only barrier holds the child physically active.
                        check(release.await(5,TimeUnit.SECONDS));
                        return OresScheduler.done(item);
                    });
            check(entered.await(5,TimeUnit.SECONDS));
            try { check(pending.cancel(false) && !pending.isDone()); }
            finally { release.countDown(); }
            try { pending.get(5,TimeUnit.SECONDS); throw new AssertionError(); }
            catch (CancellationException expected) {}
        }
    }
    static void waiterPressure() throws Exception {
        final int limit = 16384;
        Object domain = new Object();
        AsyncOnceCell<Integer> cell = new AsyncOnceCell<>(domain, limit);
        Object token = cell.enter(domain, new Object()).token();
        var receipts = new java.util.ArrayList<OresFuture<Integer>>(limit);
        for (int i = 0; i < limit; i++) receipts.add(cell.enter(domain, new Object()).receipt());
        rejects(RejectedExecutionException.class, () -> cell.enter(domain, new Object()));
        for (int i = 0; i < limit; i += 2) check(receipts.get(i).cancel(false));
        for (int i = 0; i < limit; i += 2) {
            check(receipts.get(i).isCancelled());
            receipts.set(i, cell.enter(domain, new Object()).receipt());
        }
        rejects(RejectedExecutionException.class, () -> cell.enter(domain, new Object()));
        check(cell.retired(token, 42, null));
        for (var receipt : receipts) check(receipt.get(1, TimeUnit.SECONDS) == 42);
        System.out.println("16384 waiters, 8192 withdrawals and replacements passed");
    }
    public static void main(String[] args) throws Exception {
        pollJoins(); cells(); observe(); waiterPressure();
        System.out.println("join, cells, one-shot and observers passed");
        scheduled(1); scheduled(4);
        System.out.println("scheduler 1 and 4 passed");
    }
}
