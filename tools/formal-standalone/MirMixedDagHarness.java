package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.LinkedScalarMir.*;

/** Explicit path-set oracle for actual production MIR, not a source frontend proof. */
final class MirMixedDagHarness {
    private static final Value ZERO = new Constant(0);
    private static final Instruction OP = new Arithmetic(Op.ADD, ZERO, ZERO);
    private record Trace(long work, int depth) {}
    private static Body straight(List<Instruction> code) { return new Body(0, code, ZERO); }
    private static Body branch(List<Instruction> prefix, List<Instruction> yes, List<Instruction> no) {
        return new Body(0, prefix, null, new Branch(Compare.EQ, ZERO, ZERO,
                new Region(yes, ZERO), new Region(no, ZERO)));
    }
    private static List<Instruction> region(int code, int target) {
        return switch (code) {
            case 0 -> List.of(); case 1 -> List.of(OP);
            case 2 -> List.of(new Call(target, List.of()));
            case 3 -> List.of(new Call(target, List.of()), new Call(target, List.of()));
            default -> throw new AssertionError();
        };
    }
    private static Set<Trace> join(Set<Trace> left, Set<Trace> right) {
        var result = new HashSet<Trace>();
        for (Trace l : left) for (Trace r : right)
            result.add(new Trace(l.work + r.work, Math.max(l.depth, r.depth)));
        return result;
    }
    private static Set<Trace> paths(Map<Integer, Body> graph, int id) {
        Body b = graph.get(id);
        Set<Trace> prefix = join(Set.of(new Trace(1, 1)), regionPaths(graph, b.instructions()));
        if (b.branch() == null) return prefix;
        var arms = new HashSet<>(regionPaths(graph, b.branch().yes().instructions()));
        arms.addAll(regionPaths(graph, b.branch().no().instructions()));
        return join(join(prefix, Set.of(new Trace(1, 1))), arms);
    }
    private static Set<Trace> regionPaths(Map<Integer, Body> graph, List<Instruction> code) {
        Set<Trace> states = Set.of(new Trace(0, 1));
        for (Instruction i : code) {
            var choices = new HashSet<Trace>();
            if (i instanceof Call c) {
                for (Trace t : paths(graph, c.target())) choices.add(new Trace(t.work + 1, t.depth + 1));
            } else choices.add(new Trace(1, 1));
            states = join(states, choices);
        }
        return states;
    }
    private static int check(Map<Integer, Body> graph, int entry) {
        var traces = paths(graph, entry);
        long maxWork = traces.stream().mapToLong(Trace::work).max().orElseThrow();
        int maxDepth = traces.stream().mapToInt(Trace::depth).max().orElseThrow();
        Cost actual = verify(graph, entry, 0);
        if (actual.work() != maxWork || actual.depth() != maxDepth)
            throw new AssertionError(actual + " expected " + maxWork + "/" + maxDepth);
        return traces.size();
    }
    private static void equal(Map<Integer, Body> graph, int entry, long work, int depth) {
        if (!verify(graph, entry, 0).equals(new Cost(work, depth))) throw new AssertionError("boundary");
    }
    private static void reject(Map<Integer, Body> graph, int entry, String reason) {
        try { emitVerified(graph, entry, 0, true); throw new AssertionError("accepted " + reason); }
        catch (IllegalArgumentException e) { if (!e.getMessage().contains(reason)) throw e; }
    }
    private static List<Instruction> randomRegion(SplittableRandom rng, int id) {
        var code = new ArrayList<Instruction>();
        for (int i = rng.nextInt(3); i > 0; i--)
            code.add(id > 0 && rng.nextBoolean() ? new Call(rng.nextInt(id), List.of()) : OP);
        return code;
    }
    public static void main(String[] args) {
        int configs = 0, entries = 0; long tracePairs = 0;
        for (int a = 0; a < 64; a++) for (int b = 0; b < 64; b++) {
            var graph = Map.of(0, straight(List.of(OP)),
                    1, branch(region(a % 4, 0), region(a / 4 % 4, 0), region(a / 16, 0)),
                    2, branch(region(b % 4, 1), region(b / 4 % 4, 1), region(b / 16, 1)));
            for (int id = 0; id < 3; id++) { tracePairs += check(graph, id); entries++; }
            configs++;
        }
        var rng = new SplittableRandom(0x4174746fL);
        for (int trial = 0; trial < 1000; trial++) {
            int n = rng.nextInt(2, 8); var graph = new HashMap<Integer, Body>();
            for (int id = 0; id < n; id++) {
                var prefix = randomRegion(rng, id);
                graph.put(id, rng.nextBoolean() ? straight(prefix) : branch(prefix, randomRegion(rng, id), randomRegion(rng, id)));
            }
            for (int id = 0; id < n; id++) { tracePairs += check(graph, id); entries++; }
        }
        var graph = new HashMap<Integer, Body>(); graph.put(0, straight(List.of()));
        for (int id = 1; id < 14; id++) graph.put(id, straight(region(3, id - 1)));
        graph.put(14, branch(List.of(OP, OP), region(3, 13), region(3, 13)));
        equal(graph, 14, 65536, 15);
        graph.put(14, branch(List.of(OP, OP, OP), region(3, 13), region(3, 13)));
        reject(graph, 14, "execution work budget");
        reject(graph, 0, "execution work budget");
        graph.clear(); graph.put(0, straight(List.of()));
        for (int id = 1; id < 16; id++) graph.put(id, branch(List.of(), region(2, id - 1), List.of()));
        equal(graph, 15, 46, 16);
        graph.put(16, branch(List.of(), List.of(), region(2, 15)));
        reject(graph, 16, "call depth budget");
        equal(Map.of(0, branch(List.of(), Collections.nCopies(127, OP), Collections.nCopies(128, OP))), 0, 130, 1);
        reject(Map.of(0, branch(List.of(), Collections.nCopies(128, OP), Collections.nCopies(128, OP))), 0, "function inventory");
        System.out.printf("MIR_MIXED_DAG_PASS exhaustive=%d seeded=1000 entry_checks=%d distinct_trace_pairs=%d boundaries=7%n", configs, entries, tracePairs);
    }
}
