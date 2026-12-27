package dev.oreslang.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Trusted-host regression, not a compiler-generated actor or scheduler proof. */
public final class ActorIoTwoWorkerV1Smoke {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("two-worker settlement invariant");
    }
    private static void denied(Runnable operation) {
        try { operation.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("invalid receipt accepted");
    }
    private static void debt(ActorRetirementLedgerV1 ledger, int handlers, int cancelled,
                             int callbacks, long bytes, boolean drained) {
        var s = ledger.retirement_debt();
        check(s.closing() && s.handlers() == handlers && s.cancel_requested() == cancelled
            && s.callbacks() == callbacks && s.allocating() == 0 && s.io() == 0
            && s.used_bytes() == bytes && s.free() + handlers + cancelled + callbacks == s.capacity()
            && s.can_retire() == drained);
        check(ledger.try_retire() == drained);
    }
    private static void release(Pipe.SinkChannel sink, int index) throws IOException {
        check(sink.write(ByteBuffer.wrap(new byte[]{(byte)(41 + index)})) == 1);
    }
    public static void main(String[] args) throws Exception {
        int cases = 0, reads = 0, zero = 0;
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int mode = 0; mode < 8; mode++) for (int round = 0; round < 16; round++) {
                // Both zero-extent and normal I/O workers block on actual pipe reads.
                // A zero-extent operation reads into its own one-byte local scratch.
                int[] sizes = {8, round % 2 == 0 ? 16 : 0};
                var ledger = new ActorRetirementLedgerV1(3, sizes[0] + sizes[1]);
                var peer = new ActorRetirementLedgerV1(2, 0);
                var h = ledger.begin_handler();
                var ph = peer.begin_handler();
                var pt = peer.launch_io(ph, 0);
                var workers = List.of(new ActorIoExecutionV1(ledger, h, sizes[0]),
                                      new ActorIoExecutionV1(ledger, h, sizes[1]));
                var p0 = Pipe.open();
                try (var src0 = p0.source(); var sink0 = p0.sink()) {
                    var p1 = Pipe.open();
                    try (var src1 = p1.source(); var sink1 = p1.sink()) {
                        var sources = List.of(src0, src1);
                        var sinks = List.of(sink0, sink1);
                        var entered = new CountDownLatch(2);
                        final int faults = mode;
                        var futures = new java.util.ArrayList<Future<ActorIoExecutionV1.Completion>>();
                        for (int worker = 0; worker < 2; worker++) {
                            final int index = worker;
                            futures.add(pool.submit(() -> workers.get(index).run(buffer -> {
                                entered.countDown();
                                var target = buffer.capacity() == 0 ? ByteBuffer.allocate(1) : buffer;
                                check(sources.get(index).read(target) == 1);
                                check(target.get(0) == (byte)(41 + index));
                                if ((faults & (1 << index)) != 0) throw new IOException("injected");
                            })));
                        }
                        check(entered.await(5, TimeUnit.SECONDS));
                        ledger.close(); ledger.finish_handler(h); peer.close(); peer.finish_handler(ph);
                        for (var w : workers) { check(w.request_cancel()); check(!w.request_cancel()); }
                        debt(ledger, 0, 2, 0, sizes[0] + sizes[1], false);
                        denied(() -> ledger.complete_io(pt));
                        int first = (mode >> 2) & 1, second = 1 - first;
                        for (int index : new int[]{first, second}) {
                            release(sinks.get(index), index);
                            var c = futures.get(index).get(5, TimeUnit.SECONDS);
                            check(c.buffer().capacity() == sizes[index]);
                            if (sizes[index] != 0) check(c.buffer().get(0) == (byte)(41 + index));
                            check((c.error() != null) == ((mode & (1 << index)) != 0));
                            if (c.error() != null) check("injected".equals(c.error().getMessage()));
                            boolean last = index == second;
                            if (!last) check(!futures.get(second).isDone());
                            long before = last ? sizes[index] : sizes[0] + sizes[1];
                            long after = last ? 0 : sizes[second];
                            debt(ledger, 0, last ? 0 : 1, 1, before, false);
                            denied(() -> peer.start_callback(c.ticket()));
                            ledger.start_callback(c.ticket());
                            debt(ledger, 1, last ? 0 : 1, 0, before, false);
                            ledger.finish_handler(c.ticket());
                            denied(() -> ledger.finish_handler(c.ticket()));
                            debt(ledger, 0, last ? 0 : 1, 0, after, last);
                            check(peer.io_budget().used() == 0 && !peer.try_retire());
                            reads++;
                        }
                        check(ledger.stats().retired());
                        peer.complete_io(pt); peer.start_callback(pt); peer.finish_handler(pt);
                        check(peer.try_retire());
                        if (sizes[1] == 0) zero++;
                        cases++;
                    }
                }
            }
        }
        check(cases == 128 && reads == 256 && zero == 64);
        System.out.println("JAVA_TWO_WORKER_PASS cases=128 pipe_reads=256 zero_extent=64 guest=no");
    }
}
