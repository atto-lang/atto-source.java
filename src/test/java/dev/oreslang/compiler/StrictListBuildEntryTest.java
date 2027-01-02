package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.nio.file.Path;
import java.util.Map;

public final class StrictListBuildEntryTest {
    public static void main(String[] args) throws Exception {
        new StrictListBuildTest(source -> {
            var result = OresCompiler.compileForBuildStrictAtto(source, BuildOptions.library(Map.of()));
            Ast.CheckedTaskCaptures.requireProgramEpoch(result.program());
            return result.program();
        }).verify(Path.of(args[0]));
    }
}
