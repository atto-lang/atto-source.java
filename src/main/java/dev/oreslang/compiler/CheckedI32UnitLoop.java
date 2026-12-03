package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.util.List;

/** Narrow, opt-in constant-stride loop shape; a plan is produced only by checked admission. */
final class CheckedI32UnitLoop {
    private CheckedI32UnitLoop() {}
    static final int MAX_TRIPS=64;
    record Shape(String name,Ast.Expr start,Ast.Expr end,Ast.Expr stride, boolean ascending, boolean subtract) {}
    record Plan(String name,int start,int trips,long delta) {
        long value(int k) { return (long)start+k*delta; }
    }

    static Shape shape(Ast.ForStmt loop) {
        if (!(loop.initializer() instanceof Ast.BindingStmt init)
                || init.kind()!=Ast.BindingKind.LET || init.mutableReferent()
                || init.inferredTypeName()!=null
                || init.declaredType()==null || !init.declaredType().name().equals("i32")
                || !init.declaredType().arguments().isEmpty() || init.declaredType().inferArguments()
                || !scalarEndpoint(init.initializer())
                || !(loop.condition() instanceof Ast.BinaryExpr cond)
                || !(cond.operator().equals("<") || cond.operator().equals(">"))
                || !(cond.left() instanceof Ast.NameExpr index)
                || !index.name().equals(init.name())
                || !scalarEndpoint(cond.right())
                || (cond.right() instanceof Ast.NameExpr bound && bound.name().equals(init.name()))
                || !(loop.update() instanceof Ast.AssignExpr update)
                || !(update.target() instanceof Ast.NameExpr target)
                || !target.name().equals(init.name())
                || !(update.value() instanceof Ast.BinaryExpr add)
                || !(add.operator().equals("+") || add.operator().equals("-"))
                || !(add.left() instanceof Ast.NameExpr previous)
                || !previous.name().equals(init.name())
                || !scalarEndpoint(add.right())
                || (add.right() instanceof Ast.NameExpr step && step.name().equals(init.name())))
            throw deny("unsupported loop shape");
        checkBody(loop.body(),0);
        return new Shape(init.name(),init.initializer(),cond.right(),add.right(),
                cond.operator().equals("<"),add.operator().equals("-"));
    }

    static Plan plan(Shape shape,long start,long end,long stride) {
        if (start<Integer.MIN_VALUE || start>Integer.MAX_VALUE
                || end<Integer.MIN_VALUE || end>Integer.MAX_VALUE
                || stride<Integer.MIN_VALUE || stride>Integer.MAX_VALUE)
            throw deny("header outside i32");
        // Mathematical delta can be +2^31 for subtraction of MIN.
        // All operations below fit long, including the capped final update.
        long delta=shape.subtract()?-stride:stride;
        if (shape.ascending()?delta<=0:delta>=0)
            throw deny("zero or wrong-direction stride");
        long distance=shape.ascending()?end-start:start-end;
        long magnitude=Math.abs(delta);
        long trips=distance<=0?0:1+(distance-1)/magnitude;
        if (trips>MAX_TRIPS) throw deny("trip count exceeds "+MAX_TRIPS);
        long terminal=start+trips*delta;
        if (terminal<Integer.MIN_VALUE || terminal>Integer.MAX_VALUE)
            throw deny("final induction update may overflow i32");
        return new Plan(shape.name(),(int)start,(int)trips,delta);
    }

    private static boolean scalarEndpoint(Ast.Expr expr) {
        return expr instanceof Ast.NameExpr || expr instanceof Ast.LiteralExpr
                || expr instanceof Ast.UnaryExpr u && u.operator().equals("-")
                    && u.operand() instanceof Ast.LiteralExpr;
    }

    private static void checkBody(List<Ast.Stmt> body,int depth) {
        if (depth>64) throw deny("loop body too deep");
        for (Ast.Stmt stmt:body) {
            if (stmt instanceof Ast.BindingStmt || stmt instanceof Ast.ReturnStmt) continue;
            if (stmt instanceof Ast.ExprStmt e && e.expression() instanceof Ast.AssignExpr) continue;
            if (stmt instanceof Ast.IfStmt cond) {
                for (Ast.IfBranch arm:cond.branches()) checkBody(arm.body(),depth+1);
                checkBody(cond.elseBody(),depth+1);
                continue;
            }
            throw deny("loop body mutation/control unsupported: "+stmt.getClass().getSimpleName());
        }
    }

    static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("RT-CHECKED-I32-LOOP: "+why);
    }
}
