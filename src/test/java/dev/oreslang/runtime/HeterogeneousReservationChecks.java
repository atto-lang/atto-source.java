package dev.oreslang.runtime;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import dev.oreslang.runtime.HeterogeneousDataLayout.Field;
import dev.oreslang.runtime.HeterogeneousDataLayout.Kind;
import dev.oreslang.runtime.HeterogeneousDataLayout.Plan;

public final class HeterogeneousReservationChecks {
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("reservation mismatch");
    }
    private static void check(long rows, List<Field> fields, Kind kind, int lanes, List<List<Integer>> groups) {
        Plan p = new Plan(kind, rows, fields, lanes, groups, Long.MAX_VALUE, Long.MAX_VALUE);
        int alignment = 1;
        long extent = 0;
        for (var s : p.segments()) {
            alignment = Math.max(alignment, s.alignment());
            while (extent % s.alignment() != 0) extent++;
            require(s.base() == extent);
            extent += s.bytes();
        }
        long reserved = extent;
        while (reserved % alignment != 0) reserved++;
        require(p.physicalBytes() == extent && p.allocationAlignment() == alignment && p.alignedReservationBytes() == reserved);
        require(new Plan(kind, rows, fields, lanes, groups, extent, extent).physicalBytes() == extent);
        if (extent > 0) {
            try { new Plan(kind, rows, fields, lanes, groups, extent, extent - 1); throw new AssertionError("quota admitted"); }
            catch (IllegalStateException expected) { /* expected */ }
        }
    }
    public static void run() {
        int checks = 0;
        for (int a = 1; a <= 4096; a *= 2) {
            for (int b = 1; b <= 4096; b *= 2) {
                for (int rows : new int[]{0,1,2,3,5,7,8,9,17,33}) {
                    var fields = List.of(new Field(a,a), new Field(b,b), new Field(1,1));
                    check(rows, fields, Kind.AOS, 1, List.of()); checks++;
                    check(rows, fields, Kind.SOA, 1, List.of()); checks++;
                    for (int lanes=1; lanes<=1024; lanes*=2) {
                        check(rows, fields, Kind.AOSOA, lanes, List.of()); checks++;
                    }
                    check(rows, fields, Kind.SOAOS, 1, List.of(List.of(2,0),List.of(1))); checks++;
                    check(rows, fields, Kind.SOAOS, 1, List.of(List.of(1),List.of(0),List.of(2))); checks++;
                }
            }
        }
        var wide = new ArrayList<Field>(List.of(new Field(8,8), new Field(4,4), new Field(4,4), new Field(4,4), new Field(1,1), new Field(1,1), new Field(1,1)));
        Plan limit = new Plan(Kind.SOA, Long.MAX_VALUE / 23, wide);
        require(limit.physicalBytes() == Long.MAX_VALUE - 2 && limit.allocationAlignment() == 8);
        try { limit.alignedReservationBytes(); throw new AssertionError("rounded overflow admitted"); }
        catch (ArithmeticException expected) { /* expected */ }
        List<Integer> oversized = new AbstractList<>() {
            @Override public int size() { return Integer.MAX_VALUE; }
            @Override public Integer get(int i) { throw new AssertionError("oversized group inspected"); }
        };
        try { new Plan(Kind.SOAOS, 1, List.of(new Field(1,1)), 1, List.of(oversized), 16, 16); throw new AssertionError("oversized group admitted"); }
        catch (IllegalArgumentException expected) { /* expected */ }
        require(checks == 25350);
        System.out.println("JAVA_RESERVATION_PASS cases=" + checks);
    }
    public static void main(String[] args) { run(); }
}
