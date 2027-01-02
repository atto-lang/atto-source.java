package dev.oreslang.compiler;

import java.nio.file.Path;

/** Offline build entrypoint for checked HTTP source roots. */
public final class HttpRootAotCli {
    private HttpRootAotCli() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("usage: HttpRootAotCli ENTRY.atto CLASS_DIRECTORY");
        System.out.println(HttpRootAotCompiler.compile(Path.of(args[0]), System.getenv(), Path.of(args[1])).binaryName());
    }
}
