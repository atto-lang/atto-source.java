package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * HOST_WITNESS only: real JVM threads and a single immutable publication
 * descriptor. Not ActorRuntime integration, durable storage, or a proof of
 * physical actor quiescence. Counters stand for already authenticated receipts.
 */
public final class AtomicDeploymentPublicationWitness {
    record Descriptor(long epoch, long code, long route, long receipt, long checkpoint) {}
    static final class Preparation {
        final long epoch;
        private Preparation(long epoch) { this.epoch = epoch; }
    }
    static final class Coordinator {
        private final AtomicReference<Descriptor> committed =
            new AtomicReference<>(new Descriptor(1, 1, 1, 1, 0));
        private Preparation pending;
        private long pins, mail, acknowledged, queued;
        Descriptor observe() { return committed.get(); }
        synchronized Preparation prepare(long expected) {
            if (pending != null || committed.get().epoch() != expected ||
                expected == Long.MAX_VALUE) return null;
            return pending = new Preparation(expected);
        }
        synchronized boolean pin() {
            if (pending != null || pins == Long.MAX_VALUE) return false;
            pins++; return true;
        }
        synchronized void release() {
            if (pins == 0) throw new IllegalStateException("no pin");
            pins--;
        }
        synchronized boolean enqueue() {
            if (queued >= 8) return false;
            queued++; return true;
        }
        synchronized boolean dispatch() {
            if (pending != null || queued == 0 || mail >= 8) return false;
            queued--; mail++; return true;
        }
        synchronized void complete() {
            if (mail == 0 || acknowledged == Long.MAX_VALUE)
                throw new IllegalStateException("invalid completion");
            mail--; acknowledged++;
        }
        synchronized boolean publish(Preparation t) {
            if (t == null || t != pending || t.epoch != committed.get().epoch()
                || pins != 0 || mail != 0) return false;
            long next = Math.addExact(t.epoch, 1);
            // Allocate all fallible state before publication. One reference is
            // the only observable committed authority; no separate route setter.
            Descriptor candidate = new Descriptor(next, next, next, next, acknowledged);
            committed.set(candidate);
            pending = null;
            return true;
        }
        synchronized boolean abort(Preparation t) {
            if (t == null || t != pending) return false;
            pending = null; return true;
        }
        synchronized long queued() { return queued; }
    }
    private static void require(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
    private static void check(Descriptor d) {
        require(d.epoch()==d.code() && d.epoch()==d.route() &&
            d.epoch()==d.receipt(), "torn committed descriptor");
    }
    private static void await(CountDownLatch l) throws InterruptedException {
        require(l.await(10, TimeUnit.SECONDS), "barrier timeout");
    }
    private static void round(ExecutorService pool, boolean abort) throws Exception {
        var c = new Coordinator();
        require(c.pin() && c.enqueue() && c.dispatch(), "old work admitted");
        require(c.enqueue(), "queued successor admitted");
        var start = new CountDownLatch(1);
        Future<Preparation> a = pool.submit(() -> { await(start); return c.prepare(1); });
        Future<Preparation> b = pool.submit(() -> { await(start); return c.prepare(1); });
        start.countDown();
        var pa = a.get(10,TimeUnit.SECONDS);
        var pb = b.get(10,TimeUnit.SECONDS);
        require((pa==null)!=(pb==null), "one prepare winner");
        var ticket = pa==null?pb:pa;
        require(!c.pin() && !c.dispatch() && !c.publish(ticket), "both barriers");
        require(c.enqueue(), "admission continues");
        var foreign = new Coordinator().prepare(1);
        require(!c.publish(foreign) && !c.abort(foreign), "foreign ticket");
        var drain = new CountDownLatch(1);
        Future<?> release = pool.submit(() -> { await(drain); c.release(); return null; });
        Future<?> complete = pool.submit(() -> { await(drain); c.complete(); return null; });
        drain.countDown();
        release.get(10,TimeUnit.SECONDS); complete.get(10,TimeUnit.SECONDS);
        var observeStart = new CountDownLatch(1);
        var oldSeen = new CountDownLatch(1);
        var published = new CountDownLatch(1);
        Future<Integer> observer = pool.submit(() -> {
            await(observeStart);
            Descriptor old = c.observe(); check(old);
            require(old.epoch()==1 && old.checkpoint()==0, "old descriptor");
            oldSeen.countDown();
            int observations=0;
            for(int i=0;i<128;i++) { check(c.observe()); observations++; }
            await(published);
            Descriptor after=c.observe(); check(after);
            require(after.epoch()==(abort?1:2) &&
                after.checkpoint()==(abort?0:1), "final descriptor");
            return observations+2;
        });
        Future<Boolean> publisher = pool.submit(() -> {
            await(oldSeen);
            try { return abort?c.abort(ticket):c.publish(ticket); }
            finally { published.countDown(); }
        });
        observeStart.countDown();
        require(publisher.get(10,TimeUnit.SECONDS), "terminal result");
        require(observer.get(10,TimeUnit.SECONDS)==130, "observer count");
        require(!c.publish(ticket) && !c.abort(ticket), "consumed ticket");
        require(c.queued()==2, "accepted queue preserved");
        if (!abort) require(c.prepare(1)==null, "stale epoch");
        require(c.dispatch(), "successor dispatch");
        c.complete();
        require(c.dispatch(), "second successor dispatch"); c.complete();
        var next=c.prepare(abort?1:2);
        require(next!=null && c.publish(next), "fresh generation");
        check(c.observe());
        require(c.observe().checkpoint()==3 && c.queued()==0, "state continuity");
    }
    public static void main(String[] args) throws Exception {
        var pool=Executors.newFixedThreadPool(4);
        try {
            for(int i=0;i<128;i++) { round(pool,false); round(pool,true); }
        } finally {
            pool.shutdownNow();
            require(pool.awaitTermination(10,TimeUnit.SECONDS), "pool shutdown");
        }
        System.out.println("ATOMIC_PUBLICATION_HOST_WITNESS_PASS rounds=256 observations=33280 commits=128 aborts=128");
    }
}
