package dev.oreslang.launcher;

import dev.oreslang.parser.ListAot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;
import java.util.concurrent.TimeUnit;

/** Explicit local Linux list profile. Never retry with an interpreter or another backend. */
final class ListBuildCommand {
    private ListBuildCommand() {}

    private static Path configured(String key) throws IOException {
        String value = System.getenv(key);
        if (value == null || !Path.of(value).isAbsolute())
            throw new IOException(key + " must be an absolute path");
        return Path.of(value).toRealPath();
    }

    private static void runTool(Path directory, String... command) throws IOException, InterruptedException {
        ProcessBuilder tool = new ProcessBuilder(command).directory(directory.toFile());
        tool.redirectError(ProcessBuilder.Redirect.INHERIT);
        tool.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        var env = tool.environment();
        env.clear();
        env.put("PATH", "/usr/bin:/bin");
        env.put("HOME", directory.toString());
        env.put("TMPDIR", directory.toString());
        env.put("LC_ALL", "C.UTF-8");
        Process child = tool.start();
        try {
            child.getOutputStream().close();
            if (!child.waitFor(10, TimeUnit.MINUTES)) throw new IOException("compiler timed out");
            if (child.exitValue() != 0) throw new IOException("compiler failed with exit " + child.exitValue());
        } finally {
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
        }
    }

    private static void packageGuest(Path generated, Path output) throws IOException {
        var javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) throw new IOException("a full JDK is required for --list-jar");
        int rc = javac.run(null, null, null, "-proc:none", "-g:none", "-classpath",
                generated.toString(), "-d", generated.toString(), generated.resolve("Guest.java").toString());
        if (rc != 0) throw new IOException("guest compilation failed with exit " + rc);
        try (var jar = new JarOutputStream(Files.newOutputStream(output))) {
            // Only the entry class and manifest are runtime inputs. Normalize timestamps.
            JarEntry manifest = new JarEntry("META-INF/MANIFEST.MF");
            manifest.setTime(0);
            jar.putNextEntry(manifest);
            jar.write("Manifest-Version: 1.0\r\nMain-Class: Guest\r\n\r\n"
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            jar.closeEntry();
            JarEntry entry = new JarEntry("Guest.class");
            entry.setTime(0);
            jar.putNextEntry(entry);
            Files.copy(generated.resolve("Guest.class"), jar);
            jar.closeEntry();
        }
    }

    private static boolean target(String arg) {
        return "--list-native".equals(arg) || "--list-jar".equals(arg) || "--list-llvm".equals(arg);
    }

    static boolean handles(String[] args) {
        return args.length >= 2 && "build".equals(args[0]) && (target(args[1]) || (args.length == 3 && args[1].endsWith(".atto")));
    }

    static int run(String[] args) throws InterruptedException {
        // The existing three-argument device build only accepts .ores.
        if (handles(args) && args.length == 3 && args[1].endsWith(".atto"))
            args = new String[]{"build", args[2].endsWith(".jar") ? "--list-jar" : "--list-native", args[1], args[2]};
        if (args.length != 4 || !"build".equals(args[0])
                || !target(args[1])) {
            System.err.println("usage: build [--list-native|--list-jar|--list-llvm] SOURCE.atto NEW_OUTPUT");
            return 2;
        }
        try {
            Path input = Path.of(args[2]).toAbsolutePath();
            Path output = Path.of(args[3]).toAbsolutePath();
            if (!args[2].endsWith(".atto") || !Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("expected a regular non-symlink .atto file");
            if (output.getParent() == null || Files.exists(output, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("output must be a fresh path");
            Path temp = Files.createTempDirectory(output.getParent().toRealPath(), ".list-build-");
            try {
                Path guest = temp.resolve("guest");
                // Compile a private snapshot, never a source file that can change between stages.
                Path source = temp.resolve("source.atto");
                try (var stream = Files.newInputStream(input, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] bytes = stream.readNBytes(131073);
                    if (bytes.length > 131072) throw new IOException("source exceeds bounded profile");
                    Files.write(source, bytes);
                }
                if ("--list-llvm".equals(args[1])) {
                    runTool(temp, "/usr/bin/python3", "-I", configured("ATTO_LIST_LLVM_DRIVER").toString(),
                            "--frontend", configured("ATTO_LIST_FRONTEND").toString(), source.toString(), guest.toString());
                } else {
                    Path generated = temp.resolve("generated");
                    ListAot.main(new String[]{source.toString(), generated.toString()});
                    if ("--list-jar".equals(args[1])) {
                        packageGuest(generated, guest);
                    } else {
                        Path bin = configured("GRAALVM_HOME").resolve("bin");
                        runTool(temp, bin.resolve("javac").toString(), "-proc:none", "-d", generated.toString(),
                                generated.resolve("Guest.java").toString());
                        runTool(temp, bin.resolve("native-image").toString(), "--no-fallback", "-Ob",
                                "-cp", generated.toString(), "-o", guest.toString(), "Guest");
                    }
                }
                if (!Files.isRegularFile(guest, LinkOption.NOFOLLOW_LINKS)
                        || (!"--list-jar".equals(args[1]) && !Files.isExecutable(guest)) || Files.size(guest) == 0)
                    throw new IOException("compiler produced no executable");
                Files.createLink(output, guest);
            } finally {
                try (var files = Files.walk(temp)) {
                    for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
                }
            }
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            System.err.println("list build: " + e.getMessage());
            return 1;
        }
    }
}
