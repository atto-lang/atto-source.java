package dev.oreslang.compiler;

import dev.oreslang.runtime.deploy.AttoRuntimeCodeV1;

import java.nio.file.Path;
import java.util.Map;

/**
 * What {@code atto-deploy --compiler atto-java} runs, for programs with ordinary actors:
 *
 * <pre>
 * build-program-v1 SOURCE DIRECTORY        prints the class to start
 * build-actor-image-v1 SOURCE ACTOR IMAGE  prints the SHA-256 of the image
 * print-actor-code-v1 SOURCE               prints the lines of {@link ActorProgramAotCompiler#describe}
 * print-runtime-code-v1                    prints the SHA-256 of the runtime, as {@code inspect} shows it
 * </pre>
 */
public final class AttoJavaCli {
    private AttoJavaCli() { }

    public static void main(String[] args) {
        try {
            System.out.print(run(args, System.getenv()));
            System.out.flush();
        } catch (Exception failure) {
            System.err.println(failure.getMessage() == null ? failure.toString() : failure.getMessage());
            System.exit(1);
        }
    }

    static String run(String[] args, Map<String, String> environment) throws Exception {
        String verb = args.length == 0 ? "" : args[0];
        if (verb.equals("build-program-v1") && args.length == 3)
            return ActorProgramAotCompiler.compile(Path.of(args[1]), environment, Path.of(args[2])).binaryName() + "\n";
        if (verb.equals("build-actor-image-v1") && args.length == 4)
            return ActorImageCli.build(Path.of(args[1]), args[2], environment, Path.of(args[3])) + "\n";
        if (verb.equals("print-actor-code-v1") && args.length == 2)
            return ActorProgramAotCompiler.describe(Path.of(args[1]), environment);
        if (verb.equals("print-runtime-code-v1") && args.length == 1) return AttoRuntimeCodeV1.ofRuntime() + "\n";
        throw new IllegalArgumentException("usage: atto-java build-program-v1 SOURCE DIRECTORY | build-actor-image-v1 SOURCE ACTOR IMAGE"
                + " | print-actor-code-v1 SOURCE | print-runtime-code-v1");
    }
}
