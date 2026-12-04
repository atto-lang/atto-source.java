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
}
