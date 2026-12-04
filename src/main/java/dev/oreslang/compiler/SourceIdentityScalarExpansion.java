package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.util.IdentityHashMap;
import java.util.List;

/** Opt-in compiler-only bridge. Enrollment must be supplied by a trusted library loader.
 *  Ordinary source parsing and macro name lookup never grant intrinsic authority.
 */
final class SourceIdentityScalarExpansion {
    private final SourceIdentityParsedSnapshot snapshot;
    private final SourceIdentityScalarBindings<Ast.MacroDecl> bindings;
    private final SourceIdentityMacroValues adapter;
    private final String packageId, logicalPath;

    SourceIdentityScalarExpansion(SourceIdentityParsedSnapshot snapshot,
            String packageId, String logicalPath, SourceIdentityMacroValues adapter,
            List<SourceIdentityScalarBindings.Entry<Ast.MacroDecl>> entries) {
        if (snapshot == null || adapter == null || entries == null)
            throw new IllegalArgumentException("missing scalar expansion context");
        // Validate even if no scalar macro is invoked.
        SourceIdentityContext.direct(packageId, logicalPath, null, 1, 1);
        this.snapshot = snapshot;
        this.packageId = packageId;
        this.logicalPath = logicalPath;
        this.adapter = adapter;
        entries = List.copyOf(entries);
        bindings = new SourceIdentityScalarBindings<>(entries);
        var declared = new IdentityHashMap<Ast.MacroDecl, Boolean>();
        for (var module : snapshot.program().modules())
            for (var declaration : module.declarations())
                if (declaration instanceof Ast.MacroDecl macro) declared.put(macro, Boolean.TRUE);
        for (var entry : entries) {
            var macro = entry.declaration();
            if (!declared.containsKey(macro) || !macro.parameters().isEmpty()
                    || macro.resultKind().list() || macro.resultKind().syntaxKind() != Ast.MacroSyntaxKind.EXPR)
                throw new IllegalArgumentException("scalar macro enrollment must match a zero-argument expression declaration in this program");
        }
    }

    void requireProgram(Ast.Program program) {
        if (program != snapshot.program())
            throw new IllegalArgumentException("scalar macro expansion requires its original parsed program");
    }

    boolean contains(Ast.MacroDecl macro) { return bindings.lookup(macro) != null; }

    Ast.LiteralExpr emit(Ast.MacroDecl macro, Ast.MacroInvocationExpr invocation) {
        var binding = bindings.lookup(macro);
        if (binding == null || !invocation.arguments().isEmpty())
            throw new IllegalArgumentException("unbound scalar macro or unexpected arguments");
        var value = snapshot.evaluateResolved(adapter, binding, invocation.site(),
                packageId, logicalPath, null, null, List.of());
        return switch (value) {
            case SourceIdentityMacroValues.TextValue text -> new Ast.LiteralExpr(text.value());
            case SourceIdentityMacroValues.CoordinateValue coordinate -> new Ast.LiteralExpr(coordinate.value());
            case SourceIdentityMacroValues.UuidValue ignored ->
                    throw new IllegalStateException("UUID AST lowering is not admitted by scalar expansion");
        };
    }
}
