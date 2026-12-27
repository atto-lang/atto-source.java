package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.runtime.ReadyPolicyState.Decision.*;

/** Real host-component differential check, not guest execution. */
public final class ReadyPolicyStateSmoke {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Ready policy mismatch");
    }
    private static final class Oracle {
        final ReadyPolicyState.Config p;
        final List<Long> times = new ArrayList<>();
        long now, credit;
        Oracle(ReadyPolicyState.Config p) { this.p = p; credit = p.burst() * p.period(); }
        void tick() { now++; if (p.burst() != 0) credit = Math.min(p.burst() * p.period(), credit + p.rate()); }
        boolean ready() {
            if (p.limit() != 0 && times.size() >= p.limit()) return false;
            if (!times.isEmpty() && now - times.get(times.size()-1) < p.cooldown()) return false;
            long n = 0;
            for (long t : times) if (now - t < p.period()) n++;
            return (p.rate() == 0 || n < p.rate()) && (p.burst() == 0 || credit >= p.period());
        }
        void verifyDeadline(ReadyPolicyState state) {
            var prediction = state.nextEligible(now);
            if (p.limit() != 0 && times.size() >= p.limit()) {
                check(prediction.kind() == ReadyPolicyState.DeadlineKind.EXHAUSTED);
                return;
            }
            var copy = new Oracle(p);
            copy.times.addAll(times); copy.now = now; copy.credit = credit;
            while (!copy.ready() && copy.now - now < 8) copy.tick();
            check(copy.ready() && prediction.tick() == copy.now);
            check(prediction.kind() == (copy.now == now ? ReadyPolicyState.DeadlineKind.READY : ReadyPolicyState.DeadlineKind.FUTURE));
        }
        void commit() { times.add(now); if (p.burst() != 0) credit -= p.period(); }
    }
    public static void main(String[] args) {
        long edges = 0, traces = 0;
        for (long r = 0; r <= 3; r++) for (long p = r == 0 ? 0 : 1; p <= (r == 0 ? 0 : 4); p++)
        for (long b = 0; b <= r; b++) for (long cd = 0; cd <= 2; cd++) for (long lim = 0; lim <= 2; lim++) {
            var cfg = new ReadyPolicyState.Config(r,p,b,cd,lim);
            for (int seq = 0; seq < 729; seq++) {
                var state = new ReadyPolicyState(cfg,3); var ref = new Oracle(cfg); int digits = seq;
                for (int j = 0; j < 6; j++, digits /= 3) {
                    check((state.probe(ref.now) == ELIGIBLE) == ref.ready());
                    ref.verifyDeadline(state);
                    if (digits % 3 == 0) ref.tick();
                    else if (digits % 3 == 1) {
                        boolean expected = ref.ready();
                        check(state.tryCommit(ref.now,true) == expected);
                        if (expected) ref.commit();
                    } else check(!state.tryCommit(ref.now,false));
                    check((state.probe(ref.now) == ELIGIBLE) == ref.ready());
                    ref.verifyDeadline(state);
                    edges++;
                }
                traces++;
            }
        }
        var cfg = new ReadyPolicyState.Config(100,1000,20,0,0);
        var a = new ReadyPolicyState(cfg,128); var sibling = new ReadyPolicyState(cfg,128);
        for (int i = 0; i < 20; i++) check(a.tryCommit(0,true));
        check(!a.tryCommit(0,true) && !a.tryCommit(9,true));
        check(a.tryCommit(10,true) && sibling.tryCommit(0,true));
        for (long t = 20; t <= 800; t += 10) check(a.tryCommit(t,true));
        check(!a.tryCommit(999,true) && a.tryCommit(1000,true));
        check(a.probe(999) == INVALID);
        long m = Long.MAX_VALUE;
        var huge = new ReadyPolicyState(new ReadyPolicyState.Config(3,m/2,2,0,0),3);
        check(huge.tryCommit(0,true) && huge.tryCommit(0,true) && huge.tryCommit(m,true));
        var invalid = new ReadyPolicyState(new ReadyPolicyState.Config(3,m,2,0,0),3);
        check(invalid.probe(0) == INVALID && !invalid.tryCommit(0,true));
        check(new ReadyPolicyState(new ReadyPolicyState.Config(4,1,0,0,0),3).probe(0) == INVALID);
        var once = new ReadyPolicyState(new ReadyPolicyState.Config(0,0,0,0,1),3);
        check(!once.tryCommit(0,false) && once.tryCommit(0,true) && !once.tryCommit(m,true));
        var late = new ReadyPolicyState(new ReadyPolicyState.Config(1,2,0,0,0),1);
        check(late.tryCommit(m-1,true));
        check(late.nextEligible(m).kind() == ReadyPolicyState.DeadlineKind.OUT_OF_RANGE);
        check(late.nextEligible(m-2).kind() == ReadyPolicyState.DeadlineKind.INVALID);
        var exact = new ReadyPolicyState(new ReadyPolicyState.Config(1,1,0,0,0),1);
        check(exact.tryCommit(m-1,true));
        check(exact.nextEligible(m-1).tick() == m);
        check(exact.nextEligible(m).kind() == ReadyPolicyState.DeadlineKind.READY);
        check(once.nextEligible(m).kind() == ReadyPolicyState.DeadlineKind.EXHAUSTED);
        check(invalid.nextEligible(0).kind() == ReadyPolicyState.DeadlineKind.INVALID);
        check(traces == 242757 && edges == 1456542);
        System.out.println("READY_POLICY_HOST_PASS traces=" + traces + " transitions=" + edges + " deadlines=" + edges * 2);
    }
}
