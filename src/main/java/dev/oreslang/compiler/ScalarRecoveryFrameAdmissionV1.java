package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.*;

/**
 * Restricted checked source recovery capture layout. Only a closed single
 * synchronous main, constant int factories and a final literal return or
 * explicit raise of a literal built-in Error are admitted. No ordinary throw
 * routing, caller-chain search, suspension, external captures, or codegen.
 */
public final class ScalarRecoveryFrameAdmissionV1 {
    private ScalarRecoveryFrameAdmissionV1() {}
    public record Capture(int owner, long value, int offset, boolean delegates) {}
    public record Plan(List<Capture> captures, List<Integer> visited,
                       long result, int stackBytes, int reachableStates) {
        public Plan { captures = List.copyOf(captures); visited = List.copyOf(visited); }
    }
    record Handler(long value, boolean delegates) {}
    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_SCALAR_RECOVERY_FRAME_V1: " + why);
    }
    private static boolean simple(Ast.TypeRef t, String name) {
        return t != null && t.name().equals(name) && !t.isBorrow()
                && !t.inferArguments() && t.arguments().isEmpty();
    }
    private static long literal(Ast.Expr expr) {
        if (!(expr instanceof Ast.LiteralExpr l) || !(l.value() instanceof Long n))
            throw deny("requires int literal");
        return n;
    }
    public static Plan lower(String source, int stackBudget) {
        if (source == null || source.length() > 65536) throw deny("source budget");
        var parsed = dev.oreslang.parser.Parser.parse(source);
        if (!parsed.imports().isEmpty()) throw deny("imports unsupported");
        return lowerChecked(OresCompiler.analyze(parsed), stackBudget);
    }
    private static Ast.RuntimeCallExpr runtime(Ast.Stmt stmt, String op) {
        if (!(stmt instanceof Ast.ExprStmt s) ||
                !(s.expression() instanceof Ast.RuntimeCallExpr r) ||
                !r.operation().equals(op) || r.arguments().size() != 1)
            throw deny("requires " + op + " statement");
        return r;
    }
    private static Handler handler(Ast.Stmt stmt) {
        var r = runtime(stmt, "recover");
        if (!(r.arguments().getFirst() instanceof Ast.CallExpr factory)
                || factory.origin() != Ast.CallOrigin.DIRECT || factory.typeArgumentsPresent()
                || factory.arguments().size() != 1
                || !(factory.callee() instanceof Ast.LambdaExpr outer)
                || outer.nonLexical() || outer.declaredReturnType() != null
                || outer.parameters().size() != 1
                || !(outer.expressionBody() instanceof Ast.LambdaExpr inner)
                || inner.nonLexical() || inner.declaredReturnType() != null
                || inner.parameters().size() != 2 || inner.blockBody() == null
                || inner.blockBody().size() != 1)
            throw deny("requires closed scalar recovery factory");
        var p = outer.parameters().getFirst();
        var error = inner.parameters().get(0);
        var cursor = inner.parameters().get(1);
        if (!simple(p.type(),"int") || p.structural() || p.mutable() || p.consuming()
                || p.name().equals(error.name()) || p.name().equals(cursor.name())
                || error.name().equals(cursor.name())
                || error.mutable() || cursor.mutable() || error.consuming() || cursor.consuming()
                || error.structural() || cursor.structural())
            throw deny("requires distinct immutable bindings");
        long value = literal(factory.arguments().getFirst());
        Ast.Stmt body = inner.blockBody().getFirst();
        if (body instanceof Ast.ReturnStmt ret && ret.value() instanceof Ast.NameExpr name
                && name.name().equals(p.name())) return new Handler(value,false);
        if (body instanceof Ast.ExprStmt s && s.expression() instanceof Ast.CallExpr c
                && c.origin() == Ast.CallOrigin.DIRECT && !c.typeArgumentsPresent()
                && c.arguments().isEmpty() && c.callee() instanceof Ast.MemberExpr member
                && member.member().equals("next") && member.receiver() instanceof Ast.NameExpr n
                && n.name().equals(cursor.name())) return new Handler(value,true);
        throw deny("handler must return capture or terminally delegate");
    }
    static Plan lowerChecked(Ast.Program program, int stackBudget) {
        if (!program.imports().isEmpty() || !program.exports().isEmpty()
                || program.modules().size()!=1) throw deny("closed module required");
        var module=program.modules().getFirst();
        // The parser injects the built-in Error product for recover/raise.
        // Admit exactly that canonical declaration, not arbitrary named Error
        // classes or other executable declarations.
        var canonical = dev.oreslang.parser.Parser.parse(
                "pub fnc main(): int { raise! new Error(\"canonical\"); }")
                .modules().getFirst().declarations().stream()
                .filter(d -> d instanceof Ast.ClassDecl c && c.name().equals("Error"))
                .findFirst().orElseThrow(() -> deny("canonical Error unavailable"));
        var functions = module.declarations().stream()
                .filter(d -> d instanceof Ast.FunctionDecl).toList();
        if (!module.annotations().isEmpty() || !module.contracts().isEmpty()
                || module.declarations().size()!=2 || functions.size()!=1
                || module.declarations().stream().filter(canonical::equals).count()!=1
                || !(functions.getFirst() instanceof Ast.FunctionDecl fn)
                || !fn.name().equals("main") || fn.kind()!=Ast.CallableKind.FNC
                || fn.actorKind()!=Ast.ActorKind.NONE || fn.async() || fn.suspends()
                || fn.generator() || fn.structural() || fn.nonLexical() || fn.trapped()
                || !fn.parameters().isEmpty() || !fn.genericParameters().isEmpty()
                || !fn.annotations().isEmpty() || !fn.effects().isEmpty()
                || !simple(fn.returnType(),"int")) throw deny("closed synchronous int main required");
        var body=fn.body();
        int count=body.size()-1;
        if (count<1 || count>MAX_OWNERS) throw deny("requires 1..8 handlers and final exit");
        var handlers=new ArrayList<Handler>();
        for(int i=0;i<count;i++) handlers.add(handler(body.get(i)));
        Ast.Stmt end=body.getLast();
        if(end instanceof Ast.ReturnStmt ret) return plan(handlers,false,literal(ret.value()),stackBudget);
        var raise=runtime(end,"raise");
        if (!(raise.arguments().getFirst() instanceof Ast.NewExpr error)
                || !simple(error.type(),"Error") || error.arguments().size()!=1
                || !(error.arguments().getFirst() instanceof Ast.LiteralExpr msg)
                || !(msg.value() instanceof String)) throw deny("requires literal built-in Error");
        return plan(handlers,true,0,stackBudget);
    }
    private static Node event(Op op,int owner,int next) {
        return new Node(op,owner,-1,Exit.NONE,List.of(next));
    }
    /** Package-private referenceable planning boundary, not executable authority. */
    static Plan plan(List<Handler> input,boolean raise,long normalResult,int budget) {
        if(input==null || input.isEmpty() || input.size()>MAX_OWNERS) throw deny("inventory");
        final List<Handler> hs;
        try { hs=List.copyOf(input); } catch(NullPointerException e) { throw deny("null handler"); }
        if(hs.isEmpty() || hs.size()>MAX_OWNERS) throw deny("inventory");
        int count=hs.size();
        var cfg=new ArrayList<Node>();
        var caps=new ArrayList<AggregateCfgFrameLayout.Capture>();
        var visited=new ArrayList<Integer>();
        for(int i=0;i<count;i++) {
            cfg.add(event(Op.CREATE,i,cfg.size()+1));
            caps.add(new AggregateCfgFrameLayout.Capture(8,8,false));
        }
        long result=normalResult;
        if(raise) {
            boolean resolved=false;
            for(int i=count-1;i>=0;i--) {
                visited.add(i);
                cfg.add(event(Op.READ,i,cfg.size()+1));
                if(!hs.get(i).delegates()) {
                    result=hs.get(i).value();resolved=true;break;
                }
            }
            // Do not translate an unhandled Error to an invented scalar result.
            if(!resolved) throw deny("unhandled raise outside scalar result profile");
        }
        // All captures, including unvisited older registrations, retire once.
        for(int i=count-1;i>=0;i--)cfg.add(event(Op.DROP,i,cfg.size()+1));
        cfg.add(new Node(Op.NOP,-1,-1,Exit.NORMAL,List.of()));
        var layout=AggregateCfgFrameLayout.plan(caps,Collections.nCopies(count,false),cfg,true,budget,0);
        var captures=new ArrayList<Capture>();
        for(int i=0;i<count;i++) {
            var slot=layout.slots().get(i);
            if(slot.storage()!=Storage.STACK) throw deny("non-stack capture");
            captures.add(new Capture(i,hs.get(i).value(),slot.offset(),hs.get(i).delegates()));
        }
        return new Plan(captures,visited,result,layout.stackBytes(),layout.reachableStates());
    }
}
