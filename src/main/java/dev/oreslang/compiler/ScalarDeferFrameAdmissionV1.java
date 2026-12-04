package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

/**
 * Closed scalar defer registration profile, extracted from the real checked
 * AST. The plan models required lexical retirement on normal and exceptional
 * cleanup paths. It is not a runtime cleanup implementation, authority grant,
 * full MIR, or physical stack-allocation certificate.
 */
public final class ScalarDeferFrameAdmissionV1 {
    private ScalarDeferFrameAdmissionV1() {}
    public record CaptureSlot(int owner, long value, int offset, int bytes, int alignment) {}
    public record Plan(List<CaptureSlot> captures, List<Integer> cleanupOrder,
                       long returnValue, int stackBytes, int reachableStates) {
        public Plan {
            captures = List.copyOf(captures);
            cleanupOrder = List.copyOf(cleanupOrder);
        }
    }

    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_SCALAR_DEFER_FRAME_V1: " + why);
    }
    private static boolean scalar(Ast.TypeRef t) {
        return t != null && t.name().equals("int") && !t.isBorrow()
                && !t.inferArguments() && t.arguments().isEmpty();
    }
    private static long literal(Ast.Expr e) {
        if (!(e instanceof Ast.LiteralExpr l) || !(l.value() instanceof Long n))
            throw deny("requires an int literal");
        return n;
    }
    private static long capture(Ast.Stmt stmt) {
        if (!(stmt instanceof Ast.DeferStmt defer)) throw deny("only explicit defer registration admitted");
        Ast.CallExpr factory = defer.boundFactory();
        if (factory == null || factory.arguments().size() != 1
                || !(factory.callee() instanceof Ast.LambdaExpr outer)
                || outer.nonLexical() || outer.declaredReturnType() != null
                || outer.parameters().size() != 1
                || !(outer.expressionBody() instanceof Ast.LambdaExpr inner)
                || inner.nonLexical() || inner.declaredReturnType() != null
                || !inner.parameters().isEmpty() || inner.blockBody() == null
                || inner.blockBody().size() != 1)
            throw deny("requires literal scalar bound factory with a nullary braced cleanup");
        var p = outer.parameters().getFirst();
        if (!scalar(p.type()) || p.structural() || p.mutable() || p.consuming())
            throw deny("requires immutable int capture");
        // No arbitrary call, additional capture, mutation, or dynamic effects
        // are inferred: admit exactly the one known source cleanup call shape.
        if (!(inner.blockBody().getFirst() instanceof Ast.ExprStmt statement)
                || !(statement.expression() instanceof Ast.CallExpr call)
                || call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent()
                || !(call.callee() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr root)
                || !root.name().equals("stdio") || !member.member().equals("println")
                || call.arguments().size() != 1
                || !(call.arguments().getFirst() instanceof Ast.NameExpr arg)
                || !arg.name().equals(p.name()))
            throw deny("requires stdio.println of the single captured scalar");
        return literal(factory.arguments().getFirst());
    }

    // Compiler facade supplies only the type- and ownership-checked program.
    static Plan lowerChecked(Ast.Program program, int stackBudget) {
        if (!program.imports().isEmpty() || !program.exports().isEmpty()
                || program.modules().size() != 1)
            throw deny("requires a closed single module");
        var module = program.modules().getFirst();
        if (!module.annotations().isEmpty() || !module.contracts().isEmpty()
                || module.declarations().size() != 1
                || !(module.declarations().getFirst() instanceof Ast.FunctionDecl fn)
                || !fn.name().equals("main") || fn.kind() != Ast.CallableKind.FNC
                || fn.actorKind() != Ast.ActorKind.NONE || fn.async() || fn.suspends()
                || fn.generator() || fn.structural() || fn.nonLexical() || fn.trapped()
                || !fn.parameters().isEmpty() || !fn.genericParameters().isEmpty()
                || !fn.annotations().isEmpty() || !fn.effects().isEmpty()
                || !scalar(fn.returnType()))
            throw deny("requires one ordinary synchronous int main");
        var body = fn.body();
        int count = body.size() - 1;
        if (count <= 0 || count > MAX_OWNERS
                || !(body.getLast() instanceof Ast.ReturnStmt ret))
            throw deny("requires 1..8 defer registrations and final literal return");
        long result = literal(ret.value());
        var values = new ArrayList<Long>();
        var caps = new ArrayList<AggregateCfgFrameLayout.Capture>();
        for (int i = 0; i < count; i++) {
            values.add(capture(body.get(i)));
            caps.add(new AggregateCfgFrameLayout.Capture(8, 8, false));
        }
        // Literal arguments are nonthrowing within this source profile. The
        // cleanup call may succeed or fail. Both outcomes retire this logical
        // capture; an earlier failure is retained as a pending-exception bit
        // while all older cleanup obligations are traversed in LIFO order.
        var builder = new Builder(count);
        int cleanup = builder.cleanup(count - 1, false);
        for (int i = 0; i < count; i++) {
            builder.nodes.set(i, node(Op.CREATE, i, Exit.NONE,
                    i + 1 == count ? cleanup : i + 1));
        }
        var layout = AggregateCfgFrameLayout.plan(caps,
                java.util.Collections.nCopies(count, false), builder.nodes, true, stackBudget, 0);
        var slots = new ArrayList<CaptureSlot>();
        var order = new ArrayList<Integer>();
        for (int i = 0; i < count; i++) {
            var slot = layout.slots().get(i);
            if (slot.storage() != Storage.STACK) throw deny("unexpected non-stack placement");
            slots.add(new CaptureSlot(i, values.get(i), slot.offset(), slot.bytes(), slot.alignment()));
            order.add(count - 1 - i);
        }
        return new Plan(slots, order, result, layout.stackBytes(), layout.reachableStates());
    }
    private static Node node(Op op, int owner, Exit exit, Integer... successors) {
        return new Node(op, owner, -1, exit, List.of(successors));
    }
    private static final class Builder {
        final ArrayList<Node> nodes = new ArrayList<>();
        final int[][] entries;
        Builder(int count) {
            for (int i = 0; i < count; i++) nodes.add(null);
            entries = new int[count + 1][2];
            for (int[] row : entries) Arrays.fill(row, -1);
        }
        int add(Node n) {
            if (nodes.size() >= MAX_NODES) throw deny("CFG budget");
            nodes.add(n);
            return nodes.size() - 1;
        }
        int cleanup(int owner, boolean failed) {
            int bit = failed ? 1 : 0;
            int cached = entries[owner + 1][bit];
            if (cached >= 0) return cached;
            if (owner < 0) {
                int end = add(node(Op.NOP, -1, failed ? Exit.EXCEPTIONAL : Exit.NORMAL));
                entries[0][bit] = end;
                return end;
            }
            int ok = add(node(Op.DROP, owner, Exit.NONE, cleanup(owner - 1, failed)));
            // Once a pending error exists, success and failure have identical
            // abstract lifetime/exit state. Merge those two outcomes here.
            int id = failed
                    ? add(node(Op.READ, owner, Exit.NONE, ok))
                    : add(node(Op.READ, owner, Exit.NONE, ok,
                        add(node(Op.DROP, owner, Exit.NONE, cleanup(owner - 1, true)))));
            entries[owner + 1][bit] = id;
            return id;
        }
    }
}
