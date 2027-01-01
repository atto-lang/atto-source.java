package dev.oreslang.compiler;

import java.nio.file.Path;

/** Offline entrypoint for the closed, synchronous nominal AOT profile. */
public final class StaticNominalAotCli {
    private static final String MAP = "--coverage-map=", UNIT = "--coverage-unit=";
    private StaticNominalAotCli() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 4 && args[0].startsWith(MAP) && args[1].startsWith(UNIT)) {
            var covered = StaticNominalAotCompiler.compileExecutableWithCoverage(Path.of(args[2]), System.getenv(),
                    args[1].substring(UNIT.length()), Path.of(args[3]), Path.of(args[0].substring(MAP.length())));
            System.out.println(covered.binaryName());
            return;
        }
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: StaticNominalAotCli "
                    + "[--coverage-map=MAP.json --coverage-unit=logical/path.atto] ENTRY.atto CLASS_DIRECTORY");
        }
        var generated = StaticNominalAotCompiler.compileExecutable(
                Path.of(args[0]), System.getenv(), Path.of(args[1]));
        System.out.println(generated.binaryName());
    }
}
