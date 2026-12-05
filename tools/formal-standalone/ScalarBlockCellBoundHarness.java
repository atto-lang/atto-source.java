package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

final class ScalarBlockCellBoundHarness {
    static long cases, reused, reads;
    static Value operand(int v) { return v < 0 ? new Literal(17) : new Ref(v); }
    static void require(boolean yes, String why) { if (!yes) throw new AssertionError(why); }
    static boolean uses(Arithmetic a, int v) { return a.left().equals(new Ref(v)) || a.right().equals(new Ref(v)); }
    static void read(Value v, int[] storage, List<Integer> slots) {
        if (v instanceof Ref r) { require(storage[slots.get(r.index())] == r.index(), "lost live value"); reads++; }
    }
    static void check(int arity, List<Arithmetic> ops, List<Value> terminal) {
        var entry = new Block(arity, ops, new Jump(new Edge(1, terminal)));
        var exit = new Block(terminal.size(), List.of(), new Return(new Literal(0)));
        var plan = ScalarBlockStackPlan.plan(List.of(entry, exit), arity);
        var block = plan.blocks().getFirst();
        int lower = arity;
        for (int i = 0; i < ops.size(); i++) {
            int live = 0;
            for (int v = 0; v < arity + i; v++) {
                boolean needed = terminal.contains(new Ref(v));
                for (int j = i + 1; j < ops.size(); j++) needed |= uses(ops.get(j), v);
                if (needed) live++;
            }
            lower = Math.max(lower, live + 1);
        }
        require(block.cells() == lower, "nonoptimal logical cell count");
        require(plan.payloadCells() == Math.max(lower, terminal.size()), "global peak");
        require(plan.edgeScratchCells() == terminal.size(), "edge scratch");
        require(plan.totalCellBytes() == 8 * (plan.payloadCells() + terminal.size()), "byte bound");
        int[] storage = new int[block.cells()]; Arrays.fill(storage, -1);
        var slots = block.valueSlots();
        for (int v = 0; v < arity; v++) storage[slots.get(v)] = v;
        for (int i = 0; i < ops.size(); i++) {
            var op = ops.get(i); read(op.left(), storage, slots); read(op.right(), storage, slots);
            storage[slots.get(arity + i)] = arity + i;
        }
        for (Value v : terminal) read(v, storage, slots);
        cases++; if (lower < arity + ops.size()) reused++;
    }
    static void visit(int arity, ArrayList<Arithmetic> ops) {
        int n = arity + ops.size();
        for (int mask = 0; mask < (1 << n); mask++) {
            var terminal = new ArrayList<Value>();
            for (int v = 0; v < n; v++) if ((mask & (1 << v)) != 0) terminal.add(new Ref(v));
            check(arity, ops, terminal);
        }
        if (ops.size() == 3) return;
        for (int a = -1; a < n; a++) for (int b = -1; b < n; b++) {
            ops.add(new Arithmetic(Op.ADD, operand(a), operand(b)));
            visit(arity, ops); ops.removeLast();
        }
    }
    public static void main(String[] args) {
        for (int a = 0; a <= 3; a++) visit(a, new ArrayList<>());
        require(cases == 1062073 && reused == 1023606 && reads == 8096446, "shared reference counts");
        System.out.printf("PRODUCTION_CELL_BOUND_PASS cases=%d reused=%d reads=%d%n", cases, reused, reads);
    }
}
