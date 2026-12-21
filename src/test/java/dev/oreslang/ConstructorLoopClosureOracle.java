package dev.oreslang;

import dev.oreslang.types.ConstructorFlowState;
import java.util.List;
import java.util.Set;

/** Exhaust zero-or-more loop iterations over two fields, including exceptional
 * backedges represented by the writes completed before a caught failure.
 * This exercises the production domain, not the AST-to-effect translation. */
public final class ConstructorLoopClosureOracle {
    private static final List<String> NAMES = List.of("a", "b");
    private static final List<Set<String>> FIXED = List.of(
            Set.of(), Set.of("a"), Set.of("b"), Set.of("a", "b"));

    private static ConstructorFlowState apply(ConstructorFlowState s, int effect) {
        for (int i = 0; i < effect % 3; i++) s = s.write("a");
        for (int i = 0; i < effect / 3; i++) s = s.write("b");
        return s;
    }

    private static ConstructorFlowState abstractHeader(int start, int choices) {
        var entry = apply(ConstructorFlowState.blank(NAMES), start);
        var header = entry;
        // Each strict increase enlarges at least one of two intervals of width <= 2.
        for (int i = 0; i <= 4; i++) {
            var next = entry;
            for (int e = 0; e < 9; e++)
                if ((choices & (1 << e)) != 0) next = next.join(apply(header, e));
            if (next.equals(header)) return header;
            header = next;
        }
        throw new AssertionError("nonconverging constructor state");
    }

    // Independent collecting semantics. Each base-3 digit records 0, 1 or >=2 writes.
    private static int reachable(int start, int choices) {
        int frontier = 1 << start, seen = 0;
        while (frontier != 0) {
            int s = Integer.numberOfTrailingZeros(frontier);
            seen |= 1 << s;
            for (int e = 0; e < 9; e++) {
                if ((choices & (1 << e)) == 0) continue;
                int a = Math.min(2, s % 3 + e % 3);
                int b = Math.min(2, s / 3 + e / 3);
                frontier |= 1 << (a + 3 * b);
            }
            frontier &= ~seen;
        }
        return seen;
    }

    public static void verify() {
        int checks = 0;
        for (int start = 0; start < 9; start++) {
            for (int choices = 1; choices < 512; choices++) {
                var header = abstractHeader(start, choices);
                int paths = reachable(start, choices);
                for (int fixed = 0; fixed < 4; fixed++) {
                    boolean expected = true;
                    for (int s = 0; s < 9; s++) {
                        if ((paths & (1 << s)) == 0) continue;
                        int a = s % 3, b = s / 3;
                        expected &= a > 0 && b > 0 && ((fixed & 1) == 0 || a == 1)
                                && ((fixed & 2) == 0 || b == 1);
                    }
                    if (header.completeWithFixedFields(FIXED.get(fixed)) != expected)
                        throw new AssertionError("start=" + start + " choices=" + choices + " fixed=" + fixed);
                    checks++;
                }
            }
        }
        if (checks != 18396) throw new AssertionError(checks);
        System.out.println("Constructor loop publication checks passed: " + checks);
    }

    public static void main(String[] args) { verify(); }
}
