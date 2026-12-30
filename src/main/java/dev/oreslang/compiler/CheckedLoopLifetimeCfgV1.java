package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

/**
 * Checked-source control-flow extraction for a deliberately closed slice:
 * immutable owned array parameters, immutable bool guards, lexical blocks,
 * if/else, loop, break, continue and void return. No local owner creation,
 * transfer, calls, borrows, effects or exceptional cleanup. Parameter tokens
 * remain live until function exit. Never exports inferred storage ranks.
 * Guards are overapproximated nondeterministically, including repeated tests.
 */
public final class CheckedLoopLifetimeCfgV1 {
    private CheckedLoopLifetimeCfgV1() {}
    public record Report(int owners, int nodes, int edges, int reachableStates, boolean cyclic) {}
    private record LoopTargets(int header, int after) {}

    static Report lowerChecked(Ast.Program program) {
        if (!program.imports().isEmpty() || !program.exports().isEmpty()
                || program.modules().size() != 1) throw deny("closed single module required");
        var module = program.modules().getFirst();
        if (!module.annotations().isEmpty() || !module.contracts().isEmpty()
                || module.declarations().size() != 1
                || !(module.declarations().getFirst() instanceof Ast.FunctionDecl fn))
            throw deny("single ordinary function required");
        if (fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE
                || fn.async() || fn.suspends() || fn.generator() || fn.structural()
                || fn.nonLexical() || fn.trapped() || !fn.effects().isEmpty()
                || !fn.annotations().isEmpty() || !fn.genericParameters().isEmpty()
                || !simple(fn.returnType(), "void") || fn.parameters().size() > 64)
            throw deny("unsupported function signature");
        Set<String> names = new HashSet<>(), flags = new HashSet<>();
        int owners = 0;
        for (var p : fn.parameters()) {
            if (!names.add(p.name()) || p.mutable() || p.structural() || p.consuming())
                throw deny("unsupported parameter");
            if (simple(p.type(), "bool")) flags.add(p.name());
            else if (array(p.type())) owners++;
            else throw deny("unsupported parameter type");
        }
        if (owners == 0 || owners > MAX_OWNERS) throw deny("owner budget");
        Builder b = new Builder(flags);
        int entry = b.reserve();
        for (int i = 0; i < owners; i++) b.reserve();
        int cleanup = b.add(Op.NOP, -1, Exit.NORMAL, List.of());
        // Reverse initialization order, all finite normal exits share cleanup.
        for (int i = 0; i < owners; i++)
            cleanup = b.add(Op.DROP, i, Exit.NONE, List.of(cleanup));
        int body = b.sequence(fn.body(), cleanup, cleanup, null, 0);
        b.put(entry, Op.NOP, -1, Exit.NONE, List.of(1));
        for (int i = 0; i < owners; i++)
            b.put(i + 1, Op.CREATE, i, Exit.NONE, List.of(i + 1 == owners ? body : i + 2));
        var verified = AggregateCfgLifetimeAdmission.verify(
                java.util.Collections.nCopies(owners, false), b.nodes, true);
        int edges = b.nodes.stream().mapToInt(n -> n.successors().size()).sum();
        return new Report(owners, b.nodes.size(), edges, verified.reachableStates(), cyclic(b.nodes));
    }

    private static boolean simple(Ast.TypeRef t, String name) {
        return t != null && !t.isBorrow() && !t.inferArguments()
                && t.name().equals(name) && t.arguments().isEmpty();
    }
    private static boolean array(Ast.TypeRef t) {
        return t != null && !t.isBorrow() && !t.inferArguments()
                && t.name().equals("Array") && t.arguments().size() == 1
                && (simple(t.arguments().getFirst(), "int") || simple(t.arguments().getFirst(), "i32"));
    }

    private static final class Builder {
        final ArrayList<Node> nodes = new ArrayList<>();
        final Set<String> flags;
        int visits;
        Builder(Set<String> flags) { this.flags = Set.copyOf(flags); }
        int reserve() {
            if (nodes.size() >= MAX_NODES) throw deny("node budget");
            nodes.add(null);
            return nodes.size() - 1;
        }
        void put(int i, Op op, int owner, Exit exit, List<Integer> edges) {
            nodes.set(i, new Node(op, owner, -1, exit, edges));
        }
        int add(Op op, int owner, Exit exit, List<Integer> edges) {
            int i = reserve();
            put(i, op, owner, exit, edges);
            return i;
        }
        int jump(int next) { return add(Op.NOP, -1, Exit.NONE, List.of(next)); }
        int sequence(List<Ast.Stmt> body, int next, int cleanup, LoopTargets loop, int depth) {
            if (depth > 32 || body.size() > MAX_NODES) throw deny("source traversal budget");
            int target = next;
            for (int i = body.size() - 1; i >= 0; i--) {
                if (++visits > MAX_NODES) throw deny("source traversal budget");
                Ast.Stmt stmt = body.get(i);
                if (stmt instanceof Ast.ReturnStmt ret) {
                    if (ret.value() != null || i != body.size() - 1) throw deny("unsupported return");
                    target = jump(cleanup);
                } else if (stmt instanceof Ast.BreakStmt) {
                    if (loop == null || i != body.size() - 1) throw deny("unsupported break");
                    target = jump(loop.after());
                } else if (stmt instanceof Ast.ContinueStmt) {
                    if (loop == null || i != body.size() - 1) throw deny("unsupported continue");
                    target = jump(loop.header());
                } else if (stmt instanceof Ast.BlockStmt block) {
                    target = sequence(block.body(), target, cleanup, loop, depth + 1);
                } else if (stmt instanceof Ast.IfStmt iff && iff.branches().size() == 1) {
                    var arm = iff.branches().getFirst();
                    if (!(arm.condition() instanceof Ast.NameExpr name) || !flags.contains(name.name()))
                        throw deny("guard must be immutable bool parameter");
                    int yes = sequence(arm.body(), target, cleanup, loop, depth + 1);
                    int no = sequence(iff.elseBody(), target, cleanup, loop, depth + 1);
                    target = add(Op.NOP, -1, Exit.NONE, yes == no ? List.of(yes) : List.of(yes, no));
                } else if (stmt instanceof Ast.LoopStmt bodyLoop) {
                    int header = reserve();
                    int first = sequence(bodyLoop.body(), header, cleanup,
                            new LoopTargets(header, target), depth + 1);
                    put(header, Op.NOP, -1, Exit.NONE, List.of(first));
                    target = header;
                } else {
                    throw deny("unsupported statement " + stmt.getClass().getSimpleName());
                }
            }
            return target;
        }
    }

    // Kahn elimination independently checks whether the projected graph has a cycle.
    private static boolean cyclic(List<Node> nodes) {
        int[] degree = new int[nodes.size()];
        for (Node n : nodes) for (int to : n.successors()) degree[to]++;
        var q = new ArrayDeque<Integer>();
        for (int i = 0; i < degree.length; i++) if (degree[i] == 0) q.add(i);
        int removed = 0;
        while (!q.isEmpty()) {
            removed++;
            for (int to : nodes.get(q.remove()).successors()) if (--degree[to] == 0) q.add(to);
        }
        return removed != nodes.size();
    }
    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("E_CHECKED_LOOP_LIFETIME_CFG_V1: " + reason);
    }
}
