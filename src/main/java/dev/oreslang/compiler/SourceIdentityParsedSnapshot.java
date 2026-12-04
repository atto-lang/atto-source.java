package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;

/** Opt-in bridge from parser-issued direct sites to canonical source coordinates. */
final class SourceIdentityParsedSnapshot {
    private final Parser.ParsedSource parsed;
    private final SourceIdentityCoordinateIndex index;

    SourceIdentityParsedSnapshot(Parser.ParsedSource parsed) {
        if (parsed == null) throw new IllegalArgumentException("missing parsed source snapshot");
        this.parsed = parsed;
        this.index = new SourceIdentityCoordinateIndex(parsed.offsets().source());
    }

    Ast.Program program() { return parsed.program(); }

    SourceIdentityCoordinates.Position position(Ast.SourceSite site) {
        return index.at(parsed.offsets().offsetOf(site));
    }

    // Package, path and routine must already be resolved by the compiler.
    SourceIdentityContext directContext(Ast.SourceSite site, String pkg, String path, String routine) {
        var p = position(site);
        return SourceIdentityContext.direct(pkg, path, routine, p.line(), p.column());
    }
    /** Called only with a resolver-checked binding, semantic keys and typed arguments.
     *  Membership and coordinate validation happen before inventory registration.
     */
    SourceIdentityMacroValues.Value evaluateResolved(SourceIdentityMacroValues adapter,
            SourceIdentityMacroValues.Binding binding, Ast.SourceSite site,
            String pkg, String path, String routine, String declaration,
            java.util.List<SourceIdentityMacroValues.Argument> args) {
        if (adapter == null) throw new IllegalArgumentException("missing source identity evaluator");
        var context = directContext(site, pkg, path, routine);
        return adapter.evaluate(binding, context, declaration, args);
    }
}
