package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Optional;
import dev.oreslang.compiler.CheckedI32IntervalMeet.Bounds;

public final class CheckedI32IntervalJoinDifferential {
    private static boolean contains(Optional<Bounds> r, long x) {
        return r.isPresent() && r.get().lo() <= x && x <= r.get().hi();
    }
    private static boolean sub(Optional<Bounds> a, Optional<Bounds> b) {
        return a.isEmpty() || b.isPresent() && b.get().lo() <= a.get().lo()
                && a.get().hi() <= b.get().hi();
    }
    private static void require(boolean b) {
        if (!b) throw new AssertionError("join differential mismatch");
    }
    public static void main(String[] args) {
        var states = new ArrayList<Optional<Bounds>>();
        states.add(Optional.empty());
        for (long lo = -4; lo <= 4; lo++) for (long hi = lo; hi <= 4; hi++)
            states.add(Optional.of(new Bounds(lo, hi)));
        long joins = 0;
        for (var a : states) for (var b : states) for (var c : states) {
            var ab = CheckedI32IntervalMeet.join(a,b);
            require(ab.equals(CheckedI32IntervalMeet.join(b,a)));
            require(CheckedI32IntervalMeet.join(a,a).equals(a));
            require(CheckedI32IntervalMeet.join(a,Optional.empty()).equals(a));
            require(sub(a,ab) && sub(b,ab));
            if (sub(a,c) && sub(b,c)) require(sub(ab,c));
            require(CheckedI32IntervalMeet.join(ab,c).equals(
                    CheckedI32IntervalMeet.join(a,CheckedI32IntervalMeet.join(b,c))));
            long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
            for (long x = -4; x <= 4; x++) if (contains(a,x) || contains(b,x)) {
                min = Math.min(min,x); max = Math.max(max,x);
            }
            Optional<Bounds> expected = min > max ? Optional.empty() : Optional.of(new Bounds(min,max));
            require(ab.equals(expected));
            joins++;
        }
        require(joins == 97336);
        System.out.println("JAVA_I32_JOIN_LATTICE_PASS configurations=" + joins);
    }
}
