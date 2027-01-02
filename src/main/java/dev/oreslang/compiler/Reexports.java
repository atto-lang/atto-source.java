package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.parser.Parser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Follows {@code export pub fnc x as y from "./z.atto";} to the declaration it
 * publishes (atto-spec language/default-namespace-and-reexports-v1.md, section 5).
 * The original declaration keeps its identity; no wrapper is made.
 */
final class Reexports {
    private Reexports() { }

    /** A public file-root declaration and the module and unit that own it. */
    record Origin(String unitId, Ast.ModuleDecl module, Ast.Decl declaration) { }

    private static String publishedName(Ast.ImportDecl reexport) {
        return reexport.namespace().substring(ImportRules.REEXPORT_PREFIX.length());
    }

    /** One published name has one meaning within a file. */
    static void validate(String unitId, Ast.Program program) {
        Set<String> names = new HashSet<>();
        for (Ast.ImportDecl imported : program.imports()) {
            if (!ImportRules.isReexport(imported)) continue;
            String name = publishedName(imported);
            boolean declared = program.modules().stream().anyMatch(module ->
                    module.name().equals(name) && module.visibility() == Ast.Visibility.PUBLIC
                            || module.name().equals(Parser.ROOT_MODULE)
                            && module.declarations().stream().anyMatch(each -> name.equals(publicName(each))));
            if (!names.add(name) || declared) {
                throw new IllegalArgumentException("'" + unitId + "' publishes '" + name + "' twice");
            }
        }
    }

    private static String publicName(Ast.Decl declaration) {
        return switch (declaration) {
            case Ast.FunctionDecl fn when fn.visibility() == Ast.Visibility.PUBLIC -> fn.name();
            case Ast.ClassDecl klass when klass.visibility() == Ast.Visibility.PUBLIC -> klass.name();
            case Ast.InterfaceDecl iface when iface.visibility() == Ast.Visibility.PUBLIC -> iface.name();
            case Ast.EnumDecl enumeration when enumeration.visibility() == Ast.Visibility.PUBLIC -> enumeration.name();
            case Ast.TypeAliasDecl alias when alias.visibility() == Ast.Visibility.PUBLIC -> alias.name();
            default -> null;
        };
    }

    /** Null when the unit does not re-export {@code name} with this kind. */
    static Origin find(String unitId, Ast.ImportKind kind, String name, Map<String, Ast.Program> programs,
                       Map<String, Map<String, String>> resolutions) {
        Set<String> visited = new HashSet<>();
        while (true) {
            Ast.ImportDecl step = null;
            for (Ast.ImportDecl imported : programs.get(unitId).imports()) {
                if (ImportRules.isReexport(imported) && imported.kind() == kind
                        && publishedName(imported).equals(name)) step = imported;
            }
            if (step == null) return null;
            if (!visited.add(unitId + '\0' + name)) {
                throw new IllegalArgumentException("re-export of '" + name + "' in '" + unitId + "' leads back to itself");
            }
            unitId = ImportGraph.resolveImportUnitId(unitId, step, programs.keySet(), resolutions);
            name = step.names().getFirst();
            Ast.Program target = programs.get(unitId);
            // The importing side reports a missing, private or overloaded target.
            if (target == null) return null;
            if (ImportGraph.exportedMatches(target, kind, name) == 0) continue;
            for (Ast.ModuleDecl module : target.modules()) {
                if (!module.name().equals(Parser.ROOT_MODULE)) continue;
                for (Ast.Decl declaration : module.declarations()) {
                    if (name.equals(publicName(declaration))) return new Origin(unitId, module, declaration);
                }
            }
            return null;
        }
    }

    /** The unit's file-root module with its re-exported declarations added. Empty when it publishes nothing. */
    static List<Ast.ModuleDecl> publicRoot(String unitId, Map<String, Ast.Program> programs,
                                           Map<String, Map<String, String>> resolutions) {
        Ast.Program program = programs.get(unitId);
        Ast.ModuleDecl root = null;
        for (Ast.ModuleDecl module : program.modules()) {
            if (module.name().equals(Parser.ROOT_MODULE)) root = module;
        }
        List<Ast.ImportDecl> reexports = program.imports().stream().filter(ImportRules::isReexport).toList();
        if (reexports.isEmpty()) return root == null ? List.of() : List.of(root);

        List<Ast.Decl> declarations = new ArrayList<>(root == null ? List.of() : root.declarations());
        Map<String, Origin> origins = new HashMap<>();
        for (Ast.ImportDecl reexport : reexports) {
            String name = publishedName(reexport);
            Origin origin = find(unitId, reexport.kind(), name, programs, resolutions);
            if (origin == null) {
                throw new IllegalArgumentException("'" + unitId + "' re-exports '" + reexport.names().getFirst()
                        + "', which '" + reexport.path() + "' does not publish");
            }
            origins.put(name, origin);
            declarations.add(origin.declaration() instanceof Ast.FunctionDecl fn && !fn.name().equals(name)
                    ? renamed(fn, name) : origin.declaration());
        }
        for (Origin origin : origins.values()) {
            requireNameableTypes(unitId, origin, origins);
            if (BuiltInPairs.renamed(program, programs.get(origin.unitId())) != null
                    && ForeignModuleQualifier.mentions(new Ast.ModuleDecl(origin.module().name(), List.of(), List.of(),
                            List.of(origin.declaration())), Set.of(Parser.PAIR))) {
                throw new IllegalArgumentException("'" + unitId + "' has its own type Pair and re-exports '"
                        + publicName(origin.declaration()) + "', which uses the built-in Pair");
            }
        }
        return List.of(root == null
                ? new Ast.ModuleDecl(Parser.ROOT_MODULE, List.of(), List.of(), declarations)
                : new Ast.ModuleDecl(root.name(), root.annotations(), root.contracts(), declarations, root.visibility()));
    }

    /**
     * A signature names its own file's types by short name, and this file may
     * declare another type with that name. Accept the signature only if the same
     * types are re-exported here under the same names.
     */
    private static void requireNameableTypes(String unitId, Origin origin, Map<String, Origin> origins) {
        Ast.ModuleDecl alone = new Ast.ModuleDecl(origin.module().name(), List.of(), List.of(), List.of(origin.declaration()));
        for (String type : ForeignModuleQualifier.nominalNames(origin.module())) {
            Origin published = origins.get(type);
            if (published != null && published.unitId().equals(origin.unitId())
                    && type.equals(publicName(published.declaration()))) continue;
            Set<String> one = Set.of(type);
            if (!ForeignModuleQualifier.mentions(alone, one)) continue;
            if (origin.declaration() instanceof Ast.ClassDecl klass && klass.name().equals(type)) continue;
            throw new IllegalArgumentException("'" + unitId + "' re-exports '" + publicName(origin.declaration())
                    + "', which uses type '" + type + "'; re-export that type under the same name too");
        }
    }

    private static Ast.FunctionDecl renamed(Ast.FunctionDecl fn, String name) {
        return new Ast.FunctionDecl(name, fn.kind(), fn.visibility(), fn.async(), fn.suspends(), fn.generator(),
                fn.structural(), fn.nonLexical(), fn.trapped(), fn.actorKind(), fn.genericParameters(),
                fn.parameters(), fn.returnType(), fn.annotations(), fn.body(), fn.genericSpecs(), fn.effects(), fn.namedLifetimes());
    }
}
