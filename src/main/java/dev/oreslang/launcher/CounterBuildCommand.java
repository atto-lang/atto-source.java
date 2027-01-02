package dev.oreslang.launcher;

import dev.oreslang.compiler.CounterAotCli;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;

/** Direct JVM build for the closed counter profile. Both targets use the same checked JAR. */
final class CounterBuildCommand {
    private CounterBuildCommand() {}

    static void build(Path source, Path destination, boolean nativeImage) throws IOException, InterruptedException {
        Path input = source.toAbsolutePath().normalize();
        Path output = destination.toAbsolutePath().normalize();
        if (!Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("counter build requires a regular non-symlink .atto source");
        if (output.getParent() == null || Files.exists(output, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("counter build output must be a fresh path");
        if (!nativeImage) {
            CounterAotCli.compile(input, output);
            return;
        }

        Path tool = AotBuildTools.configured("GRAALVM_HOME").resolve("bin/native-image");
        Files.createDirectories(output.getParent());
        Path temp = Files.createTempDirectory(output.getParent(), ".counter-native-");
        try {
            Path jar = temp.resolve("program.jar");
            Path binary = temp.resolve("program");
            CounterAotCli.compile(input, jar);
            AotBuildTools.runTool(temp, tool.toString(), "--no-fallback", "-Ob",
                    "-jar", jar.toString(), "-o", binary.toString());
            if (!Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isExecutable(binary) || Files.size(binary) == 0)
                throw new IOException("native-image produced no counter executable");
            Files.createLink(output, binary);
        } finally {
            try (var files = Files.walk(temp)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }
}
