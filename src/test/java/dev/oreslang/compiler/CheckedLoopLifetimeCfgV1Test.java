package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedLoopLifetimeCfgV1Test {
    private static final Ast.TypeRef ARRAY = new Ast.TypeRef("Array", List.of(Ast.TypeRef.simple("int")), false);
    private static CheckedLoopLifetimeCfgV1.Report check(Ast.Stmt... body) {
        var fn = new Ast.FunctionDecl("compute", Ast.CallableKind.FNC, Ast.Visibility.PRIVATE,
                false, List.of(), List.of(new Ast.Param(ARRAY, "a"),
                        new Ast.Param(Ast.TypeRef.simple("bool"), "flag")),
                Ast.TypeRef.simple("void"), List.of(), List.of(body));
        return CheckedLoopLifetimeCfgV1.lowerChecked(new Ast.Program(List.of(new Ast.ModuleDecl("Test", List.of(fn)))));
    }
    private static Ast.IfStmt choose(List<Ast.Stmt> yes, List<Ast.Stmt> no) {
        return new Ast.IfStmt(List.of(new Ast.IfBranch(new Ast.NameExpr("flag"), yes)), no);
    }
    @Test void actualCheckedSourceBackedge() {
        var r = OresCompiler.auditLoopLifetimeCfgStrictAtto("""
                fnc compute(Array<int> a, bool flag): void {
                    loop {
                        if flag { break; } fi
                    }
                    return;
                }
                """);
        assertEquals(new CheckedLoopLifetimeCfgV1.Report(1, 8, 8, 8, true), r);
    }
    @Test void acyclicBreakIsNotReportedAsCycle() {
        var r = check(new Ast.LoopStmt(List.of(new Ast.BreakStmt())), new Ast.ReturnStmt(null));
        assertFalse(r.cyclic());
        assertEquals(r.nodes(), r.reachableStates());
    }
    @Test void explicitContinueAndBreakHaveDifferentTargets() {
        var r = check(new Ast.LoopStmt(List.of(choose(List.of(new Ast.BreakStmt()),
                List.of(new Ast.ContinueStmt())))), new Ast.ReturnStmt(null));
        assertTrue(r.cyclic());
        assertEquals(9, r.nodes());
        assertEquals(9, r.edges());
    }
    @Test void nestedLoopTargetsNearestLoopAndPreservesOuterBackedge() {
        var inner = new Ast.LoopStmt(List.of(choose(List.of(new Ast.BreakStmt()), List.of(new Ast.ContinueStmt()))));
        var outer = new Ast.LoopStmt(List.of(inner, choose(List.of(new Ast.BreakStmt()), List.of(new Ast.ContinueStmt()))));
        var r = check(outer, new Ast.ReturnStmt(null));
        assertTrue(r.cyclic());
        assertEquals(13, r.nodes());
        assertEquals(14, r.edges());
    }
    @Test void returnInsideLoopUsesSharedExitCleanup() {
        var r = check(new Ast.LoopStmt(List.of(choose(List.of(new Ast.ReturnStmt(null)), List.of(new Ast.ContinueStmt())))));
        assertTrue(r.cyclic());
        assertEquals(r.nodes(), r.reachableStates());
    }
    @Test void rejectsNoExitAndOutOfScopeControl() {
        assertThrows(IllegalArgumentException.class, () -> check(new Ast.LoopStmt(List.of(new Ast.ContinueStmt()))));
        assertThrows(IllegalArgumentException.class, () -> check(new Ast.BreakStmt()));
        assertThrows(IllegalArgumentException.class, () -> check(new Ast.ContinueStmt()));
    }
    @Test void unsupportedEffectsAndDeclarationsFailClosedEvenInLoop() {
        assertThrows(IllegalArgumentException.class, () -> check(new Ast.LoopStmt(List.of(
                new Ast.DeferStmt(new Ast.NameExpr("a")), new Ast.BreakStmt()))));
        assertThrows(IllegalArgumentException.class, () -> check(new Ast.ExprStmt(new Ast.NameExpr("a"))));
    }
    @Test void sourceTraversalBudgetIsExplicit() {
        var many = new ArrayList<Ast.Stmt>();
        for (int i = 0; i < 257; i++) many.add(new Ast.BlockStmt(List.of()));
        assertThrows(IllegalArgumentException.class, () -> check(many.toArray(Ast.Stmt[]::new)));
    }
}
