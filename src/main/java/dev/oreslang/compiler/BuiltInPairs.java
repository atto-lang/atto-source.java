package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The built-in {@code Pair<V>} is one type in every file of a program. The
 * parser declares it in each file that uses a pair; a file that only receives
 * pairs from another file gets it here.
 */
final class BuiltInPairs {
    private BuiltInPairs() { }

    static boolean is(Ast.Decl declaration) {
        return declaration instanceof Ast.ClassDecl klass && TypeChecker.isPreludeClass(klass)
                && (klass.name().equals(Parser.PAIR) || klass.name().equals(Parser.HIDDEN_PAIR));
    }

    static boolean usedIn(Ast.Program program) {
        return root(program) instanceof Ast.ModuleDecl root && root.declarations().stream().anyMatch(BuiltInPairs::is);
    }

    /** What this file calls the built-in pair: its own or an imported Pair takes the short name. */
    static String nameIn(Ast.Program program) {
        boolean taken = program.imports().stream().anyMatch(imported -> imported.names().stream()
                .anyMatch(name -> ImportRules.localName(imported, name).equals(Parser.PAIR)))
                || root(program) instanceof Ast.ModuleDecl root && root.declarations().stream()
                        .anyMatch(declaration -> !is(declaration) && Parser.PAIR.equals(declaredName(declaration)));
        return taken ? Parser.HIDDEN_PAIR : Parser.PAIR;
    }

    /** The importer's name for a built-in pair of the source, or null if both use the short name. */
    static String renamed(Ast.Program importer, Ast.Program source) {
        return nameIn(importer).equals(Parser.HIDDEN_PAIR) && nameIn(source).equals(Parser.PAIR)
                ? Parser.HIDDEN_PAIR : null;
    }

    /** The program with the built-in pair declared, unless it has one or imports no source file. */
    static Ast.Program declaredIn(Ast.Program program) {
        if (usedIn(program) || program.imports().stream().allMatch(imported -> ImportRules.isJavaPath(imported.path())))
            return program;
        Ast.ClassDecl pair = Parser.builtInPair(nameIn(program));
        List<Ast.ModuleDecl> modules = new ArrayList<>(program.modules());
        Ast.ModuleDecl root = root(program);
        if (root == null) {
            modules.add(new Ast.ModuleDecl(Parser.ROOT_MODULE, List.of(), List.of(), List.of(pair)));
        } else {
            List<Ast.Decl> declarations = new ArrayList<>(root.declarations());
            declarations.add(pair);
            modules.set(modules.indexOf(root), new Ast.ModuleDecl(root.name(), root.annotations(), root.contracts(),
                    declarations, root.visibility()));
        }
        return new Ast.Program(program.namespace(), program.imports(), modules, program.exports(), program.constants());
    }

    static boolean usedInAny(Map<String, Ast.Program> programs) {
        return programs.values().stream().anyMatch(BuiltInPairs::usedIn);
    }

    private static Ast.ModuleDecl root(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) if (module.name().equals(Parser.ROOT_MODULE)) return module;
        return null;
    }

    private static String declaredName(Ast.Decl declaration) {
        return switch (declaration) {
            case Ast.ClassDecl value -> value.name();
            case Ast.InterfaceDecl value -> value.name();
            case Ast.TypeAliasDecl value -> value.name();
            case Ast.EnumDecl value -> value.name();
            default -> null;
        };
    }
}
