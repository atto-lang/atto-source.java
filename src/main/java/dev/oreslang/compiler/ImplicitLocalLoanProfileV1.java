package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Closed initial elaboration profile. This is not an independent borrow checker:
 * every emitted loan is an ordinary explicit operation checked by the production
 * type/ownership passes. Unknown source shapes reject rather than silently use
 * the legacy consuming binding interpretation.
 */
final class ImplicitLocalLoanProfileV1 {
    private record Local(Ast.TypeRef referent, boolean loan, String root) {}
    private final Set<String> classes = new HashSet<>();
    private int budget = 4096;

    private static IllegalArgumentException unsupported(String what) {
        return new IllegalArgumentException("E_LOCAL_LOAN_PROFILE: " + what);
    }
    private void tick(int depth) {
        if (--budget < 0 || depth > 48) throw unsupported("AST budget");
    }
    private static boolean scalar(Ast.TypeRef type) {
        return Ast.TypeRef.simple("int").equals(type) || Ast.TypeRef.simple("bool").equals(type);
    }
    private boolean nominal(Ast.TypeRef type) {
        return type != null && !type.isBorrow() && !type.inferArguments()
            && type.arguments().isEmpty() && classes.contains(type.name());
    }
    static Ast.Program elaborate(Ast.Program program) {
        return new ImplicitLocalLoanProfileV1().program(program);
    }
    private Ast.Program program(Ast.Program program) {
        if (program.namespace() != null || !program.imports().isEmpty()
                || !program.exports().isEmpty() || program.modules().size() != 1)
            throw unsupported("closed file-root source required");
        Ast.ModuleDecl root = program.modules().getFirst();
        if (!root.name().equals(Parser.ROOT_MODULE) || !root.annotations().isEmpty()
                || !root.contracts().isEmpty()) throw unsupported("file-root module required");
        for (Ast.Decl declaration : root.declarations()) {
            tick(0);
            if (declaration instanceof Ast.ClassDecl klass) {
                if (klass.actorKind() != Ast.ActorKind.NONE || klass.isAbstract()
                        || !klass.parents().isEmpty() || !klass.interfaces().isEmpty()
                        || !klass.genericParameters().isEmpty() || klass.constructor() != null
                        || !klass.methods().isEmpty() || !klass.annotations().isEmpty()
                        || !klass.sealedStateFields().isEmpty() || klass.fields().isEmpty()
                        || !classes.add(klass.name())) throw unsupported("ordinary scalar-field class required");
                for (Ast.FieldDecl field : klass.fields()) {
                    tick(1);
                    if (!scalar(field.type()) || !field.annotations().isEmpty()
                            || !(field.initializer() instanceof Ast.LiteralExpr))
                        throw unsupported("literal scalar fields required");
                }
            } else if (!(declaration instanceof Ast.FunctionDecl))
                throw unsupported("unsupported declaration");
        }
        List<Ast.Decl> declarations = new ArrayList<>();
        for (Ast.Decl declaration : root.declarations()) {
            if (!(declaration instanceof Ast.FunctionDecl fn)) {
                declarations.add(declaration);
                continue;
            }
            if (fn.kind() != Ast.CallableKind.FNC || fn.async() || fn.suspends()
                    || fn.generator() || fn.structural() || fn.nonLexical() || fn.trapped()
                    || fn.actorKind() != Ast.ActorKind.NONE || !fn.parameters().isEmpty()
                    || !fn.genericParameters().isEmpty() || !fn.annotations().isEmpty()
                    || !fn.effects().isEmpty())
                throw unsupported("sequential nongeneric parameterless function required");
            declarations.add(new Ast.FunctionDecl(fn.name(), fn.kind(), fn.visibility(),
                    fn.async(), fn.suspends(), fn.generator(), fn.structural(), fn.nonLexical(),
                    fn.trapped(), fn.actorKind(), fn.genericParameters(), fn.parameters(),
                    fn.returnType(), fn.annotations(), block(fn.body(), new HashMap<>(), 0),
                    fn.genericSpecs(), fn.effects(), fn.namedLifetimes()));
        }
        return new Ast.Program(program.namespace(), program.imports(),
                List.of(new Ast.ModuleDecl(root.name(), root.annotations(), root.contracts(),
                    declarations, root.visibility())), program.exports());
    }
    private List<Ast.Stmt> block(List<Ast.Stmt> statements, Map<String,Local> outer, int depth) {
        Map<String,Local> locals = new HashMap<>(outer);
        List<Ast.Stmt> result = new ArrayList<>();
        for (Ast.Stmt statement : statements) {
            tick(depth);
            if (statement instanceof Ast.BindingStmt binding) {
                // No shadowing in this initial profile; source lookup is exact.
                if (locals.containsKey(binding.name()) || binding.inferredTypeName() != null)
                    throw unsupported("shadowed or named-inferred binding");
                Ast.Expr init = binding.initializer();
                Ast.TypeRef declared = binding.declaredType();
                Ast.TypeRef referent = declared;
                boolean loan = false;
                String root = binding.name();
                if (init instanceof Ast.NameExpr name && locals.containsKey(name.name())
                        && nominal(locals.get(name.name()).referent())) {
                    referent = locals.get(name.name()).referent();
                    if (binding.kind() != Ast.BindingKind.CONST || binding.mutableReferent())
                        throw new IllegalArgumentException("Atto ownership error: E_BORROW: implicit shared loan cannot acquire mutable or rebindable authority");
                    if (declared != null && !declared.equals(referent))
                        throw unsupported("implicit loan referent mismatch");
                    loan = true;
                    root = locals.get(name.name()).root();
                    init = new Ast.RuntimeCallExpr("borrow", List.of(init));
                } else if (init instanceof Ast.NewExpr created) {
                    referent = created.type();
                    if (!nominal(referent) || !created.arguments().isEmpty()
                            || declared != null && !declared.equals(referent))
                        throw unsupported("fresh closed class constructor required");
                } else if (init instanceof Ast.RuntimeCallExpr op) {
                    if (!Set.of("borrow", "take").contains(op.operation()) || op.arguments().size() != 1
                            || !(op.arguments().getFirst() instanceof Ast.NameExpr name)
                            || !locals.containsKey(name.name()) || !nominal(locals.get(name.name()).referent()))
                        throw unsupported("explicit local class operation required");
                    referent = locals.get(name.name()).referent();
                    loan = op.operation().equals("borrow");
                    if (loan) root = locals.get(name.name()).root();
                    // The parser normalizes const mut to VAL. Existing explicit
                    // VAL shared loans remain valid; the Borrow type, not the
                    // binding flag, controls referent authority.
                    if (loan && (binding.kind() == Ast.BindingKind.LET
                            || binding.kind() == Ast.BindingKind.CONST && binding.mutableReferent()
                            || declared != null && declared.isBorrow() && declared.mutableBorrow()))
                        throw new IllegalArgumentException("Atto ownership error: E_BORROW: explicit shared loan cannot acquire mutable or rebindable authority");
                    Ast.TypeRef target = loan && declared != null && declared.isBorrow()
                            ? declared.borrowedTarget() : declared;
                    if (target != null && !target.equals(referent))
                        throw unsupported("explicit operation referent mismatch");
                } else {
                    if (declared != null && !scalar(declared))
                        throw unsupported("non-scalar computed initializer");
                    scalarExpression(init, locals, depth+1);
                    // Inference here is scalar-only. The original checker
                    // retains the exact int/bool distinction and validates it.
                    referent = declared == null ? Ast.TypeRef.simple("int") : declared;
                }
                locals.put(binding.name(), new Local(referent, loan, root));
                Ast.TypeRef emittedType = loan ? Ast.TypeRef.borrowed(referent, false) : declared;
                result.add(new Ast.BindingStmt(binding.kind(), emittedType, binding.name(),
                    init, binding.mutableReferent(), binding.inferredTypeName()));
            } else if (statement instanceof Ast.BlockStmt nested) {
                result.add(new Ast.BlockStmt(block(nested.body(), locals, depth+1), nested.localStreamTerminal(), nested.stateGuard()));
            } else if (statement instanceof Ast.ReturnStmt returned) {
                // Preserve owned-return checking for a direct class alias.
                if (returned.value() instanceof Ast.NameExpr name && locals.containsKey(name.name())
                        && nominal(locals.get(name.name()).referent())) {
                    Local returnedLocal = locals.get(name.name());
                    if (returnedLocal.loan())
                        throw new IllegalArgumentException("Atto ownership error: E_LIFETIME: local borrowed value cannot escape its owner through return");
                    // Conservative lexical cut: no owner escape with a loan in
                    // the current scope, even if an older checker shortens an
                    // unused loan. Each reborrow retains its original root.
                    if (locals.values().stream().anyMatch(local -> local.loan()
                            && local.root().equals(returnedLocal.root())))
                        throw new IllegalArgumentException("Atto ownership error: E_BORROW: cannot return owner while lexically borrowed");
                    result.add(statement);
                } else {
                    scalarExpression(returned.value(), locals, depth+1);
                    result.add(statement);
                }
            } else if (statement instanceof Ast.ExprStmt expr && expr.expression() instanceof Ast.AssignExpr assign) {
                scalarExpression(assign.target(), locals, depth+1);
                scalarExpression(Ast.arrowSource(assign.value()), locals, depth+1);
                result.add(statement);
            } else throw unsupported("unsupported statement");
        }
        return result;
    }
    private void scalarExpression(Ast.Expr expr, Map<String,Local> locals, int depth) {
        tick(depth);
        if (expr instanceof Ast.LiteralExpr literal
                && (literal.value() instanceof Long || literal.value() instanceof Boolean)) return;
        if (expr instanceof Ast.NameExpr name && locals.containsKey(name.name())
                && !nominal(locals.get(name.name()).referent())) return;
        if (expr instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name
                && locals.containsKey(name.name()) && nominal(locals.get(name.name()).referent())) return;
        if (expr instanceof Ast.BinaryExpr binary) {
            scalarExpression(binary.left(), locals, depth+1);
            scalarExpression(binary.right(), locals, depth+1);
            return;
        }
        throw unsupported("unsupported expression");
    }
}
