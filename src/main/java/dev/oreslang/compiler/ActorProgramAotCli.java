package dev.oreslang.compiler;

import java.nio.file.Path;

/** Builds a program with ordinary actors. Prints the class to start. */
public final class ActorProgramAotCli {
    private ActorProgramAotCli() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("usage: ActorProgramAotCli ENTRY.atto OUTPUT_DIRECTORY");
        System.out.println(ActorProgramAotCompiler.compile(Path.of(args[0]), System.getenv(), Path.of(args[1])).binaryName());
    }
}
