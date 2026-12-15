package dev.oreslang.runtime;

/** Bounded host policy substrate. Caller owns the select coordinator lock.
 *  Neither probe nor a losing attempt consumes policy credit. The caller must
 *  atomically commit the channel reservation and this policy under that lock.
 *  This is not guest lowering, timer registration, or a reservation protocol.
 */
final class ReadyPolicyState {
    record Config(long rate, long period, long burst, long cooldown, long limit) {}
    enum Decision { ELIGIBLE, BLOCKED, INVALID }
    enum DeadlineKind { READY, FUTURE, EXHAUSTED, OUT_OF_RANGE, INVALID }
    record Deadline(DeadlineKind kind, long tick) {}
    private final Config config;
    private final boolean valid;
    private final long[] history;
    private int head, size;
    private long credit, last, count;
    private boolean committed;

    ReadyPolicyState(Config config, int capacity) {
        this.config = config;
        valid = config != null && capacity > 0 && capacity <= 1_000_000
            && config.rate >= 0 && config.rate <= capacity && config.period >= 0
            && config.burst >= 0 && config.cooldown >= 0 && config.limit >= 0
            && (config.rate == 0 ? config.period == 0 && config.burst == 0
                : config.period > 0 && config.burst <= config.rate
                  && config.burst <= Long.MAX_VALUE / config.period);
        history = new long[valid ? capacity : 0];
        credit = valid ? config.burst * config.period : 0;
    }
    private int expired(long now) {
        int n = 0;
        while (n < size && now - history[(head + n) % history.length] >= config.period) n++;
        return n;
    }
    private long available(long now) {
        if (config.burst == 0) return 0;
        long cap = config.burst * config.period, gap = cap - credit;
        long threshold = gap / config.rate + (gap % config.rate == 0 ? 0 : 1);
        long delta = now - last;
        return delta >= threshold ? cap : credit + config.rate * delta;
    }
    Decision probe(long now) {
        if (!valid || now < 0 || (committed && now < last)) return Decision.INVALID;
        if ((config.limit != 0 && count >= config.limit)
                || (committed && now - last < config.cooldown)) return Decision.BLOCKED;
        if (config.rate != 0 && size - expired(now) >= config.rate) return Decision.BLOCKED;
        if (config.burst != 0 && available(now) < config.period) return Decision.BLOCKED;
        return Decision.ELIGIBLE;
    }
    // Advisory only; revalidate under the coordinator lock at commit.
    Deadline nextEligible(long now) {
        if (!valid || now < 0 || (committed && now < last))
            return new Deadline(DeadlineKind.INVALID, 0);
        if (config.limit != 0 && count >= config.limit)
            return new Deadline(DeadlineKind.EXHAUSTED, 0);
        long delay = 0;
        if (committed) delay = Math.max(delay, config.cooldown - (now - last));
        if (config.rate != 0 && size - expired(now) >= config.rate)
            delay = Math.max(delay, config.period - (now - history[head]));
        if (config.burst != 0) {
            long missing = config.period - available(now);
            if (missing > 0) delay = Math.max(delay, missing / config.rate + (missing % config.rate == 0 ? 0 : 1));
        }
        if (delay > Long.MAX_VALUE - now) return new Deadline(DeadlineKind.OUT_OF_RANGE, 0);
        return new Deadline(delay == 0 ? DeadlineKind.READY : DeadlineKind.FUTURE, now + delay);
    }
    boolean tryCommit(long now, boolean authorized) {
        if (!authorized || probe(now) != Decision.ELIGIBLE) return false;
        if (config.rate != 0) {
            int n = expired(now);
            head = (head + n) % history.length;
            size -= n;
            history[(head + size) % history.length] = now;
            size++;
        }
        if (config.burst != 0) credit = available(now) - config.period;
        if (config.limit != 0) count++;
        last = now;
        committed = true;
        return true;
    }
}
