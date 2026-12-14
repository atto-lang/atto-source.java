package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import static dev.oreslang.runtime.ProtocolSessionLedgerV1.*;

public final class ProtocolAwaitArbiterV1Test {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static ProtocolSessionLedgerV1 make(long limit) {
        return new ProtocolSessionLedgerV1("Start", "End", 2, limit,
                new Rule("Start", "Read", "Start", String.class),
                new Rule("Start", "Close", "End", Integer.class));
    }
    private static void run() throws Exception {
        for (int phase = 0; phase < 4; phase++) {
            var l = make(8); var h = l.open().orElseThrow(); var peer = l.open().orElseThrow();
            check(l.prepareOutcome(h, "Wrong").kind() == PrepareKind.INVALID_TRANSITION);
            var result = l.prepareArbitrated(h, "Read"); check(result.kind() == PrepareKind.PREPARED);
            var p = result.ticket();
            check(l.prepareOutcome(h, "Read").kind() == PrepareKind.INVALID_AUTHORITY);
            check(l.stageReply(p, Integer.class) == StageReply.WRONG_REPLY);
            if (phase >= 1) check(l.admit(p));
            if (phase >= 2) check(l.commit(p));
            if (phase == 3) {
                check(l.stageReply(p, String.class) == StageReply.STAGED);
                check(l.stageReply(p, String.class) == StageReply.ALREADY_STAGED);
            }
            check(!l.cancel(p) && l.reply(p, "").isEmpty() && l.open().isEmpty());
            check(l.settleAwait(p) == new AwaitSettlement[]{AwaitSettlement.NOT_ADMITTED,
                    AwaitSettlement.OUTCOME_UNKNOWN, AwaitSettlement.COMMITTED, AwaitSettlement.DISCARDED_REPLY}[phase]);
            check(l.settleAwait(p) == AwaitSettlement.INVALID_AUTHORITY);
            check(l.claimReply(p).kind() == ClaimKind.INVALID_AUTHORITY);
            check(l.abort(peer) && l.abort(l.open().orElseThrow()));
        }
        for (long limit : new long[]{1, 2, 4}) {
            var l = make(limit); var h = l.open().orElseThrow();
            for (long n = 0; n < limit; n++) {
                var p = l.prepareArbitrated(h, "Read").ticket();
                check(l.admit(p) && l.commit(p) && l.stageReply(p, String.class) == StageReply.STAGED);
                var c = l.claimReply(p); check(c.kind() == ClaimKind.CLAIMED);
                h = c.handle(); check(l.claimReply(p).kind() == ClaimKind.INVALID_AUTHORITY);
            }
            check(l.prepareOutcome(h, "Wrong").kind() == PrepareKind.INVALID_TRANSITION);
            check(l.prepareArbitrated(h, "Read").kind() == PrepareKind.RETIRED_ORDINAL);
            check(l.prepareArbitrated(h, "Read").kind() == PrepareKind.INVALID_AUTHORITY);
        }
        var l = make(8); var peer = make(8);
        var p = l.prepareArbitrated(l.open().orElseThrow(), "Read").ticket();
        check(peer.stageReply(p, String.class) == StageReply.INVALID_AUTHORITY);
        check(peer.settleAwait(p) == AwaitSettlement.INVALID_AUTHORITY);
        check(l.restart() && l.claimReply(p).kind() == ClaimKind.INVALID_AUTHORITY);
        var old = l.prepare(l.open().orElseThrow(), "Read").orElseThrow();
        check(l.stageReply(old, String.class) == StageReply.INVALID_AUTHORITY);
        check(l.claimReply(old).kind() == ClaimKind.INVALID_AUTHORITY);
        check(l.settleAwait(old) == AwaitSettlement.INVALID_AUTHORITY && l.cancel(old));
        int cases = 0;
        for (boolean ready : new boolean[]{false, true}) for (int i=0; i<128; i++) {
            var race = make(8); var sentinel = race.open().orElseThrow();
            var ticket = race.prepareArbitrated(race.open().orElseThrow(), "Close").ticket();
            check(race.admit(ticket) && race.commit(ticket));
            if (ready) check(race.stageReply(ticket, Integer.class) == StageReply.STAGED);
            var gate = new CountDownLatch(1);
            var a = new FutureTask<Object>(() -> {
                gate.await();
                return ready ? race.claimReply(ticket) : race.stageReply(ticket, Integer.class);
            });
            var b = new FutureTask<AwaitSettlement>(() -> { gate.await(); return race.settleAwait(ticket); });
            var x = new Thread(a); var y = new Thread(b); x.start(); y.start(); gate.countDown();
            Object r = a.get(); var settled = b.get(); x.join(); y.join();
            if (ready) {
                var c = (ClaimReply) r;
                if (c.kind() == ClaimKind.CLAIMED) {
                    check(settled == AwaitSettlement.INVALID_AUTHORITY && race.complete(c.handle()));
                } else check(c.kind() == ClaimKind.INVALID_AUTHORITY && settled == AwaitSettlement.DISCARDED_REPLY);
            } else {
                check((r == StageReply.STAGED && settled == AwaitSettlement.DISCARDED_REPLY)
                        || (r == StageReply.INVALID_AUTHORITY && settled == AwaitSettlement.COMMITTED));
            }
            check(race.settleAwait(ticket) == AwaitSettlement.INVALID_AUTHORITY);
            var fresh = race.open().orElseThrow(); check(race.open().isEmpty());
            check(race.abort(sentinel) && race.abort(fresh)); cases++;
        }
        check(cases == 256);
        System.out.println("JAVA_AWAIT_ARBITER_PASS races=256 HOST_ONLY");
    }
    public static void main(String[] args) throws Exception { run(); }
}
