package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import static dev.oreslang.runtime.StdinLeaseHost.Kind.*;
import static dev.oreslang.runtime.StdinLeaseHost.Status.*;

public final class StdinLeaseHostProbe {
    private static void check(boolean b) { if (!b) throw new AssertionError("stdin lease invariant"); }
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    public static void main(String[] args) {
        var q = new StdinLeaseHost(8);
        var a = q.claim(STREAM).token();
        check(q.claim(READ).status() == CONSUMER_BUSY);
        check(q.request(a).status() == PENDING && q.request(a).status() == READ_BUSY);
        var p = q.start().ticket();
        check(q.cancel(a) && q.accounting().physical());
        var b = q.claim(READ).token();
        check(q.request(b).status() == PENDING && q.start().status() == PENDING);
        check(q.poll(a).status() == STALE_LEASE && !q.cancel(a));
        check(q.complete(p, bytes(""), false) == OK);
        var empty = q.poll(b); check(empty.status() == RECORD && empty.record().isEmpty());
        check(q.complete(p, null, false) == STALE_PHYSICAL);
        var c = q.claim(STREAM).token();
        check(q.request(c).status() == PENDING);
        p = q.start().ticket(); check(q.complete(p, bytes("é"), false) == OK);
        check(q.poll(c).record().equals("é"));
        check(q.request(c).status() == PENDING);
        p = q.start().ticket(); check(q.complete(p, null, false) == OK);
        check(q.poll(c).status() == EOF);
        check(q.request(q.claim(READ).token()).status() == EOF);
        for (byte[] bad : new byte[][] {{(byte)255}, bytes("12345"), {(byte)0xed,(byte)0xa0,(byte)0x80}}) {
            var t = new StdinLeaseHost(4); var l = t.claim(READ).token();
            check(t.request(l).status() == PENDING);
            check(t.complete(t.start().ticket(), bad, false) == OK);
            check(t.poll(l).status() == INVALID_RECORD);
            check(t.request(t.claim(READ).token()).status() == INVALID_RECORD);
        }
        var u = new StdinLeaseHost(4); var v = new StdinLeaseHost(4);
        var l = u.claim(READ).token(); var m = v.claim(READ).token();
        check(u.request(l).status() == PENDING && v.request(m).status() == PENDING);
        var up = u.start().ticket(); var vp = v.start().ticket();
        check(v.complete(up,null,false) == STALE_PHYSICAL && v.poll(l).status() == STALE_LEASE);
        check(u.cancel(l));
        var payload = bytes("😀"); check(u.complete(up,payload,false) == OK);
        payload[0] = 0; check(u.accounting().stagedBytes() == 4);
        l = u.claim(STREAM).token(); check(u.request(l).record().equals("😀"));
        check(u.request(l).status() == PENDING); up = u.start().ticket();
        u.revoke(); check(!u.quiescent() && u.claim(READ).status() == REVOKED);
        check(u.complete(up,bytes("late"),false) == OK && u.quiescent() && !u.accounting().staged());
        check(v.complete(vp,null,true) == OK && v.poll(m).status() == SOURCE_FAILURE);
        check(v.request(v.claim(READ).token()).status() == SOURCE_FAILURE);
        System.out.println("PASS Java native host stdin lease: cancellation, EOF, strict UTF-8, ownership, revocation, sticky failure");
    }
}
