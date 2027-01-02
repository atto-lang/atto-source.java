package dev.oreslang.launcher;

import dev.oreslang.compiler.SelectArmsV1;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

/** Run with a full JDK. Guest subprocesses have only java.base. */
public final class DirectJarCheck {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        String corpus = Files.readString(Path.of(args[0]));
        int count = Integer.parseInt(args[1]);
        Path dir = Files.createTempDirectory("select-jars-");
        try {
            verify(dir, corpus, count);
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }

    private static void verify(Path dir, String corpus, int count) throws Exception {
        var names = new HashSet<String>();
        int results = 0, faults = 0, rejections = 0;
        boolean checkedOutput = false;
        Path file = dir.resolve("guest.atto"), jar = dir.resolve("guest.jar");
        Path stdout = dir.resolve("stdout"), stderr = dir.resolve("stderr");
        for (String record : corpus.split("(?m)^=== ")) {
            if (record.isEmpty()) continue;
            String[] lines = record.split("\n", 3);
            String name = lines[0];
            check(names.add(name), "duplicate " + name);
            String[] parts = lines[2].split("(?m)^--- output\n", 2);
            check(parts.length == 2, name);
            Files.writeString(file, parts[0]);
            if (lines[1].startsWith("--- reject ")) {
                try {
                    SelectArmsJarV1.build(file, jar);
                    throw new AssertionError("accepted " + name);
                } catch (SelectArmsV1.Rejection error) {
                    check((error.getMessage() + "\n").equals(parts[1]), name + ": " + error);
                    check(Files.notExists(jar), "rejection produced a jar " + name);
                    rejections++;
                }
                continue;
            }
            String[] command = {"--select-arms-v1", file.toString(), "-o", jar.toString()};
            check(SelectArmsJarV1.run(command) == 0, name);
            if (!checkedOutput) {
                checkedOutput = true;
                byte[] first = Files.readAllBytes(jar);
                try {
                    SelectArmsJarV1.run(command);
                    throw new AssertionError("replaced existing jar");
                } catch (FileAlreadyExistsException expected) {
                    check(Arrays.equals(first, Files.readAllBytes(jar)), "modified existing jar");
                }
                Path second = dir.resolve("second.jar");
                SelectArmsJarV1.build(file, second);
                check(Files.mismatch(jar, second) == -1, "non-reproducible build");
            }
            try (var jf = new JarFile(jar.toFile())) {
                check(jf.stream().map(e -> e.getName()).toList().equals(
                        List.of("META-INF/MANIFEST.MF", "AttoGuest.class")), name);
                check("AttoGuest".equals(jf.getManifest().getMainAttributes().getValue("Main-Class")), name);
            }
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--limit-modules", "java.base", "-jar", jar.toString())
                    .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor();
                throw new AssertionError("timeout " + name);
            }
            String out = Files.readString(stdout), err = Files.readString(stderr);
            if (lines[1].startsWith("--- result ")) {
                check(process.exitValue() == 0 && err.isEmpty() &&
                        out.equals(lines[1].substring(11) + System.lineSeparator()), name + ": " + out + err);
                results++;
            } else {
                check(lines[1].equals("--- fault overflow") && process.exitValue() == 1 &&
                        out.isEmpty() && err.contains("java.lang.ArithmeticException") &&
                        err.contains("overflow") && err.contains("AttoGuest."), name + ": " + err);
                faults++;
            }
            Files.delete(jar);
        }
        check(names.size() == count && results > 0 && faults > 0 && rejections > 0, "incomplete corpus");
        System.out.printf("PASS %d cases: %d results, %d overflows, %d rejections%n",
                count, results, faults, rejections);
    }
}
