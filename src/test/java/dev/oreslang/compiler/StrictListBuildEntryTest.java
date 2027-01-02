package dev.oreslang.compiler;

import java.nio.file.Path;
import java.util.Map;

public final class StrictListBuildEntryTest {
    public static void main(String[] args) throws Exception {
        new StrictListBuildTest(source -> OresCompiler.compileForBuildStrictAtto(
                source, BuildOptions.library(Map.of())).program()).verify(Path.of(args[0]));
    }
}
