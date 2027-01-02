package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.runtime.LinkedProgramRunner;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Common build-time Java classfile publication for closed guest emitters. */
final class StaticJavaAotSupport {
    private StaticJavaAotSupport() { }

    static void compile(String binaryName, String javaSource, Path output) throws IOException {
        compile(Map.of(binaryName, javaSource), output);
    }

    static void compile(Map<String, String> javaSources, Path output) throws IOException {
        if (javaSources.isEmpty()) throw new IllegalArgumentException("ATTO_STATIC_AOT: no source artifacts");
        if (Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("ATTO_STATIC_AOT: output already exists");
        Path absolute = output.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        Files.createDirectories(parent);
        Path scratch = Files.createTempDirectory(parent, ".atto-static-java-aot-");
        try {
            var arguments = new ArrayList<>(List.of("--release", "22", "-proc:none", "-XDsuppressNotes", "-classpath",
                    System.getProperty("java.class.path"), "-d", scratch.toString()));
            for (var entry : new java.util.TreeMap<>(javaSources).entrySet()) {
                String binaryName = entry.getKey();
                String simpleName = binaryName.substring(binaryName.lastIndexOf('.') + 1);
                Path source = scratch.resolve(simpleName + ".java");
                if (Files.exists(source)) throw new IllegalArgumentException("ATTO_STATIC_AOT: duplicate source name");
                Files.writeString(source, entry.getValue());
                arguments.add(source.toString());
            }
            var javac = ToolProvider.getSystemJavaCompiler();
            if (javac == null || javac.run(null, null, null, arguments.toArray(String[]::new)) != 0)
                throw new IllegalArgumentException("ATTO_STATIC_AOT: build-time javac failed");
            for (String binaryName : javaSources.keySet()) {
                if (!Files.isRegularFile(scratch.resolve(binaryName.replace('.', '/') + ".class")))
                    throw new IllegalArgumentException("ATTO_STATIC_AOT: generated classfile missing");
            }
            Files.move(scratch, absolute);
        } finally {
            if (Files.exists(scratch)) {
                try (var files = Files.walk(scratch)) {
                    for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
                }
            }
        }
    }

    record ModuleTarget(String unit, Ast.ModuleDecl module) { }

    /** Resolve the same explicit import edge that the checked source graph used. */
    static ModuleTarget importedModule(LinkedProgramRunner.StaticSourceGraph graph, String callerUnit,
                                       Ast.ModuleDecl caller, String alias) {
        var unit = graph.build().units().get(callerUnit);
        List<ModuleTarget> resolved = new ArrayList<>();
        for (Ast.ImportDecl imported : unit.program().imports()) {
            if (imported.kind() != Ast.ImportKind.MODULE || imported.wildcard()) continue;
            for (String name : imported.names()) {
                if (!ImportRules.localName(imported, name).equals(alias)) continue;
                String target = ImportGraph.resolveImportUnitId(callerUnit, imported,
                        graph.build().units().keySet(), graph.resolutions());
                if (target == null || !unit.dependencies().contains(target))
                    throw new IllegalArgumentException("ATTO_STATIC_AOT: unresolved module import " + alias);
                for (Ast.ModuleDecl module : graph.build().units().get(target).program().modules()) {
                    if (module.name().equals(name) && module.visibility() == Ast.Visibility.PUBLIC)
                        resolved.add(new ModuleTarget(target, module));
                }
            }
        }
        if (resolved.size() > 1) throw new IllegalArgumentException("ATTO_STATIC_AOT: ambiguous module import " + alias);
        if (!resolved.isEmpty() && caller.declarations().stream().anyMatch(d ->
                d instanceof Ast.FieldDecl f && f.name().equals(alias)
                || d instanceof Ast.FunctionDecl fn && fn.name().equals(alias)
                || d instanceof Ast.ClassDecl c && c.name().equals(alias)))
            throw new IllegalArgumentException("ATTO_STATIC_AOT: shadowed module import " + alias);
        return resolved.isEmpty() ? null : resolved.getFirst();
    }

    static String quote(String value) {
        StringBuilder literal = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> literal.append("\\\"");
                case '\\' -> literal.append("\\\\");
                case '\n' -> literal.append("\\n");
                case '\r' -> literal.append("\\r");
                default -> {
                    if (c < 32 || c == 127) literal.append(String.format("\\%03o", (int)c));
                    else if (c >= 128) literal.append(String.format("\\u%04x", (int)c));
                    else literal.append(c);
                }
            }
        }
        return literal.append('"').toString();
    }
}
