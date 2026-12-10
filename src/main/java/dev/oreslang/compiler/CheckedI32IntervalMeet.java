package dev.oreslang.compiler;

import java.util.Optional;

/** Mathematical signed-i32 interval restriction, used only during compilation. */
final class CheckedI32IntervalMeet {
    private CheckedI32IntervalMeet() {}

    record Bounds(long lo, long hi) {
        Bounds {
            if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi)
                throw new IllegalArgumentException("invalid signed-i32 interval");
        }
    }

    static Optional<Bounds> restrict(Bounds input, long k, String operator) {
        if (k < Integer.MIN_VALUE || k > Integer.MAX_VALUE)
            throw new IllegalArgumentException("invalid signed-i32 threshold");
        long lo = input.lo(), hi = input.hi();
        switch (operator) {
            case "<" -> hi = Math.min(hi, k - 1);
            case "<=" -> hi = Math.min(hi, k);
            case ">" -> lo = Math.max(lo, k + 1);
            case ">=" -> lo = Math.max(lo, k);
            case "eq", "==" -> { lo = Math.max(lo, k); hi = Math.min(hi, k); }
            case "neq", "!=" -> {
                if (lo == k) lo++;
                if (hi == k) hi--;
            }
            default -> { return Optional.of(input); }
        }
        return lo > hi ? Optional.empty() : Optional.of(new Bounds(lo, hi));
    }
    static Bounds hull(Bounds a, Bounds b) {
        return new Bounds(Math.min(a.lo(), b.lo()), Math.max(a.hi(), b.hi()));
    }

    static Optional<Bounds> join(Optional<Bounds> a, Optional<Bounds> b) {
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        return Optional.of(hull(a.get(), b.get()));
    }
    // Widen only at a verified iterative merge point, never at an ordinary join.
    static Optional<Bounds> widen(Optional<Bounds> previous, Optional<Bounds> incoming) {
        if (previous.isEmpty()) return incoming;
        if (incoming.isEmpty()) return previous;
        Bounds a = previous.get(), b = incoming.get();
        return Optional.of(new Bounds(b.lo() < a.lo() ? Integer.MIN_VALUE : a.lo(),
                b.hi() > a.hi() ? Integer.MAX_VALUE : a.hi()));
    }
}
