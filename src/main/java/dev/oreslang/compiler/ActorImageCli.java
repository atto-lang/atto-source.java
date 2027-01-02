package dev.oreslang.compiler;

import dev.oreslang.runtime.ActorImageV1;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;

/** Offline build entrypoint for one actor image. Prints the SHA-256 that a program needs to load it. */
public final class ActorImageCli {
    private ActorImageCli() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("usage: ActorImageCli ENTRY.atto ACTOR IMAGE");
        System.out.println(build(Path.of(args[0]), args[1], System.getenv(), Path.of(args[2])));
    }

    public static String build(Path entry, String actor, Map<String, String> environment, Path image)
            throws IOException {
        Path scratch = Files.createTempDirectory("atto-actor-image-");
        try {
            Path classes = scratch.resolve("classes");
            var ordinary = ActorProgramAotCompiler.compileActor(entry, actor, environment, classes);
            String code = ordinary != null ? ordinary.binaryName()
                    : HttpReceiveAotCompiler.compile(entry, actor, environment, classes).binaryName();
            return ActorImageV1.write(classes, code, actor, image);
        } finally {
            try (var files = Files.walk(scratch)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}
