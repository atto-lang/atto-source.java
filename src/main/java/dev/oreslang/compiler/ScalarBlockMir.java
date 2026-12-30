package dev.oreslang.compiler;

import java.util.List;

/** Experimental acyclic i64 block-argument IR; no source or native admission yet. */
final class ScalarBlockMir {
    private ScalarBlockMir() {}
    sealed interface Value permits Literal, Ref {}
    record Literal(long value) implements Value {}
    record Ref(int index) implements Value {}
    enum Op { ADD, SUB, MUL }
    record Arithmetic(Op op, Value left, Value right) {}
    record Edge(int target, List<Value> arguments) {
        Edge { arguments = List.copyOf(arguments); }
    }
    enum Compare { EQ, NE, LT, LE, GT, GE }
    sealed interface Term permits Return, Jump, Branch {}
    record Return(Value value) implements Term {}
    record Jump(Edge edge) implements Term {}
    record Branch(Compare compare, Value left, Value right, Edge yes, Edge no) implements Term {}
    record Block(int arity, List<Arithmetic> instructions, Term terminal) {
        Block { instructions = List.copyOf(instructions); }
    }
    record Report(int blocks, int instructions, int maxPathWork) {}
    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_SCALAR_BLOCK_MIR_V1: " + why);
    }
    private static void value(Value v, int limit) {
        if (v instanceof Literal) return;
        if (v instanceof Ref r && r.index >= 0 && r.index < limit) return;
        throw deny("undefined local value");
    }
    private static void edge(Edge e, int from, int limit, List<Block> blocks) {
        if (e == null || e.target <= from || e.target >= blocks.size()) throw deny("forward edge required");
        if (e.arguments.size() != blocks.get(e.target).arity) throw deny("edge arity");
        for (Value v : e.arguments) value(v, limit);
    }
    static Report verify(List<Block> input, int entryArity) {
        List<Block> blocks = List.copyOf(input);
        if (blocks.isEmpty() || blocks.size() > 64 || entryArity < 0 || entryArity > 8
                || blocks.getFirst().arity != entryArity) throw deny("entry inventory");
        int inventory = 0;
        for (Block b : blocks) {
            if (b.arity < 0 || b.arity > 8 || b.instructions.size() > 256) throw deny("block inventory");
            inventory += b.instructions.size() + 1;
            if (inventory > 256) throw deny("instruction inventory");
        }
        boolean[] reachable = new boolean[blocks.size()];
        reachable[0] = true;
        for (int id = 0; id < blocks.size(); id++) {
            Block b = blocks.get(id);
            if (!reachable[id]) throw deny("unreachable block");
            int limit = b.arity;
            for (Arithmetic a : b.instructions) {
                if (a.op == null) throw deny("arithmetic opcode");
                value(a.left, limit); value(a.right, limit); limit++;
            }
            switch (b.terminal) {
                case Return ret -> value(ret.value, limit);
                case Jump j -> { edge(j.edge, id, limit, blocks); reachable[j.edge.target] = true; }
                case Branch br -> {
                    if (br.compare == null) throw deny("comparison opcode");
                    value(br.left, limit); value(br.right, limit);
                    edge(br.yes, id, limit, blocks); edge(br.no, id, limit, blocks);
                    reachable[br.yes.target] = true; reachable[br.no.target] = true;
                }
                case null -> throw deny("missing terminator");
            }
        }
        int[] work = new int[blocks.size()];
        for (int id = blocks.size() - 1; id >= 0; id--) {
            Block b = blocks.get(id);
            int tail = switch (b.terminal) {
                case Return ret -> 0;
                case Jump j -> work[j.edge.target];
                case Branch br -> Math.max(work[br.yes.target], work[br.no.target]);
            };
            work[id] = b.instructions.size() + 1 + tail;
        }
        return new Report(blocks.size(), inventory, 1 + work[0]);
    }
}
