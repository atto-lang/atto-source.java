package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

final class ScalarBlockBranchCellBoundHarness {
    static long cases, reads, reuse, asymmetric, conditionOnly;
    static Value operand(int v) { return v < 0 ? new Literal(17) : new Ref(v); }
    static void require(boolean yes, String why) { if (!yes) throw new AssertionError(why); }
    static List<Value> subset(int n, int mask) {
        var out = new ArrayList<Value>();
        for (int v = 0; v < n; v++) if ((mask & (1 << v)) != 0) out.add(new Ref(v));
        return out;
    }
    static boolean uses(Arithmetic a, int v) { return a.left().equals(new Ref(v)) || a.right().equals(new Ref(v)); }
    static void read(Value v, int[] storage, List<Integer> slots) {
        if (v instanceof Ref r) { require(storage[slots.get(r.index())] == r.index(), "lost live value"); reads++; }
    }
    static void check(int arity, List<Arithmetic> ops, List<Value> yes, List<Value> no, Value left, Value right) {
        var entry = new Block(arity, ops, new Branch(Compare.EQ, left, right, new Edge(1, yes), new Edge(2, no)));
        var exit1 = new Block(yes.size(), List.of(), new Return(new Literal(0)));
        var exit2 = new Block(no.size(), List.of(), new Return(new Literal(0)));
        var plan = ScalarBlockStackPlan.plan(List.of(entry, exit1, exit2), arity);
        var block = plan.blocks().getFirst();
        int lower = arity;
        for (int i = 0; i < ops.size(); i++) {
            int live = 0;
            for (int v = 0; v < arity + i; v++) {
                var ref = new Ref(v);
                boolean needed = yes.contains(ref) || no.contains(ref) || left.equals(ref) || right.equals(ref);
                for (int j = i + 1; j < ops.size(); j++) needed |= uses(ops.get(j), v);
                if (needed) live++;
            }
            lower = Math.max(lower, live + 1);
        }
        require(block.cells() == lower, "nonoptimal branch union count");
        int scratch = Math.max(yes.size(), no.size());
        require(plan.payloadCells() == Math.max(lower, scratch), "global peak");
        require(plan.edgeScratchCells() == scratch, "edge scratch");
        require(plan.totalCellBytes() == 8 * (plan.payloadCells() + scratch), "logical byte bound");
        int[] storage = new int[block.cells()]; Arrays.fill(storage, -1);
        var slots = block.valueSlots();
        for (int v = 0; v < arity; v++) storage[slots.get(v)] = v;
        for (int i = 0; i < ops.size(); i++) {
            var op = ops.get(i); read(op.left(), storage, slots); read(op.right(), storage, slots);
            storage[slots.get(arity + i)] = arity + i;
        }
        read(left, storage, slots); read(right, storage, slots);
        for (Value v : yes) read(v, storage, slots);
        for (Value v : no) read(v, storage, slots);
        cases++;
        if (lower < arity + ops.size()) reuse++;
        if (!yes.equals(no)) asymmetric++;
        if ((left instanceof Ref && !yes.contains(left) && !no.contains(left)) ||
            (right instanceof Ref && !yes.contains(right) && !no.contains(right))) conditionOnly++;
    }
    static void visit(int arity, ArrayList<Arithmetic> ops) {
        int n = arity + ops.size();
        for (int y = 0; y < (1 << n); y++) for (int z = 0; z < (1 << n); z++) {
            var yes = subset(n, y); var no = subset(n, z);
            for (int a = -1; a < n; a++) for (int b = -1; b < n; b++)
                check(arity, ops, yes, no, operand(a), operand(b));
        }
        if (ops.size() == 2) return;
        for (int a = -1; a < n; a++) for (int b = -1; b < n; b++) {
            ops.add(new Arithmetic(Op.ADD, operand(a), operand(b)));
            visit(arity, ops); ops.removeLast();
        }
    }
    public static void main(String[] args) {
        for (int a = 0; a <= 2; a++) visit(a, new ArrayList<>());
        require(cases > 900000 && reuse > 0 && asymmetric > 0 && conditionOnly > 0, "coverage");
        System.out.printf("PRODUCTION_BRANCH_CELL_BOUND_PASS cases=%d reuse=%d reads=%d asymmetric=%d conditionOnly=%d%n",
                cases, reuse, reads, asymmetric, conditionOnly);
    }
}
