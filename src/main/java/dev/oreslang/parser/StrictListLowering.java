package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Lower checked local comprehensions into ordinary statements before tree shaking. */
final class StrictListLowering {
    private final Map<Ast.ComprehensionExpr, Ast.TypeRef> types;
    private int next;

    private StrictListLowering(Map<Ast.ComprehensionExpr, Ast.TypeRef> types) {
        this.types = types;
    }

    static Ast.Program lower(Ast.Program parsed, int sites) {
        if (!parsed.imports().isEmpty())
            throw new IllegalArgumentException("ATTO_STRICT_IMPORT_GRAPH_UNVERIFIED: list build requires a single unit");
        if (sites > 128) throw new IllegalArgumentException("E_LIST_COUNT");
        // Count reachable lowering positions before invoking recursive visitors.
        // Unsupported placements must never slip into the ordinary backend.
        int covered = 0;
        for (var module : parsed.modules()) {
            for (var declaration : module.declarations()) {
                if (!(declaration instanceof Ast.FunctionDecl fn)) continue;
                for (var stmt : fn.body()) {
                    if (stmt instanceof Ast.BindingStmt b && b.initializer() instanceof Ast.ComprehensionExpr c) {
                        if (b.kind() != Ast.BindingKind.VAL || b.inferredTypeName() != null
                                || fn.async() || fn.generator() || fn.suspends()
                                || fn.actorKind() != Ast.ActorKind.NONE || fn.kind() != Ast.CallableKind.FNC)
                            throw error(c, "E_LIST_BUILD_CONTEXT");
                        covered += validate(c, true, 1);
                    }
                }
            }
        }
        if (covered != sites) throw new IllegalArgumentException("E_LIST_BUILD_CONTEXT");
        var checked = TypeChecker.checkTypesWithDiagnostics(parsed, true);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        if (checked.comprehensionTypes().size() != sites)
            throw new IllegalArgumentException("E_LIST_BUILD_TYPE");
        return new StrictListLowering(checked.comprehensionTypes()).rewrite(checked.program(), sites);
    }

    private static IllegalArgumentException error(Ast.ComprehensionExpr c, String code) {
        return new IllegalArgumentException(code + " at " + c.line() + ":" + c.column());
    }

    private static int validate(Ast.ComprehensionExpr c, boolean direct, int depth) {
        if (depth > 32 || c.body().qualifiers().size() > 32) throw error(c, "E_LIST_DEPTH");
        int count = 1;
        for (int i = 0; i < c.body().qualifiers().size(); ++i) {
            var part = c.body().qualifiers().get(i);
            if (!(part instanceof Ast.CompFor generator)) continue;
            Ast.Expr source = generator.source();
            if (source instanceof Ast.ComprehensionExpr nested) {
                count += validate(nested, false, depth + 1);
            } else if (source instanceof Ast.RuntimeCallExpr op) {
                if (!List.of("borrow", "take").contains(op.operation()) || op.arguments().size() != 1
                        || !(op.arguments().getFirst() instanceof Ast.NameExpr))
                    throw error(c, "E_LIST_OWNER");
                if (op.operation().equals("take") && (!direct || i != 0))
                    throw error(c, "E_LIST_MOVE_CONTEXT");
            }
        }
        if (c.body().projection().value() instanceof Ast.RuntimeCallExpr op && op.operation().equals("borrow"))
            throw error(c, "E_LIST_BORROW_ESCAPE");
        return count;
    }

    private Ast.Program rewrite(Ast.Program program, int sites) {
        var modules = new ArrayList<Ast.ModuleDecl>();
        for (var module : program.modules()) {
            var decls = new ArrayList<Ast.Decl>();
            for (var decl : module.declarations())
                decls.add(decl instanceof Ast.FunctionDecl fn ? rewrite(fn) : decl);
            modules.add(new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(),
                    decls, module.visibility()));
        }
        if (next != sites) throw new IllegalArgumentException("E_LIST_BUILD_CONTEXT");
        return new Ast.Program(program.namespace(), program.imports(), modules, program.exports());
    }

    private Ast.FunctionDecl rewrite(Ast.FunctionDecl fn) {
        int first = next;
        var body = new ArrayList<Ast.Stmt>();
        for (var stmt : fn.body()) {
            if (stmt instanceof Ast.BindingStmt b && b.initializer() instanceof Ast.ComprehensionExpr c) {
                if (b.declaredType() != null && !b.declaredType().equals(types.get(c)))
                    throw error(c, "E_LIST_PROJECTION");
                Ast.NameExpr built = materialize(c, body);
                // Publish the binding only after the last append. Its name must
                // never shadow a source or capture a reference during iteration.
                var transfer = new Ast.RuntimeCallExpr("take", List.of(built));
                body.add(new Ast.BindingStmt(b.kind(), b.declaredType(), b.name(), transfer,
                        b.mutableReferent(), b.inferredTypeName()));
            } else body.add(stmt);
        }
        if (next == first) return fn;
        return new Ast.FunctionDecl(fn.name(), fn.kind(), fn.visibility(), fn.async(), fn.suspends(),
                fn.generator(), fn.structural(), fn.nonLexical(), fn.trapped(), fn.actorKind(),
                fn.genericParameters(), fn.parameters(), fn.returnType(), fn.annotations(), body,
                fn.genericSpecs(), fn.effects(), fn.namedLifetimes());
    }

    private Ast.NameExpr materialize(Ast.ComprehensionExpr c, List<Ast.Stmt> out) {
        Ast.TypeRef type = types.get(c);
        if (type == null) throw error(c, "E_LIST_BUILD_TYPE");
        // '$' is unavailable in a source identifier.
        String name = "$list_result$" + next++;
        Ast.NameExpr dest = new Ast.NameExpr(name);
        out.add(new Ast.BindingStmt(Ast.BindingKind.VAL, type, name, new Ast.ListExpr(List.of())));
        Ast.Expr value = c.body().projection().value();
        List<Ast.Stmt> tail = List.of(new Ast.ExprStmt(new Ast.CallExpr(
                new Ast.MemberExpr(dest, "add"), List.of(value))));
        var clauses = c.body().qualifiers();
        for (int i = clauses.size() - 1; i >= 0; --i) {
            if (clauses.get(i) instanceof Ast.CompWhen guard) {
                tail = List.of(new Ast.IfStmt(List.of(new Ast.IfBranch(guard.predicate(), tail)), List.of()));
            } else {
                var generator = (Ast.CompFor) clauses.get(i);
                var level = new ArrayList<Ast.Stmt>();
                Ast.Expr source = generator.source();
                // A dependent source belongs inside every earlier loop and guard.
                if (source instanceof Ast.ComprehensionExpr nested) source = materialize(nested, level);
                level.add(new Ast.ForOfStmt(Ast.BindingKind.CONST, generator.binder(), source, tail));
                tail = List.copyOf(level);
            }
        }
        out.addAll(tail);
        return dest;
    }
}
