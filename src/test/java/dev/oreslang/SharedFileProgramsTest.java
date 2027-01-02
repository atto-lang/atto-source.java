package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * The programs for std.fs that the other compilers run too, each in an empty folder.
 * The first lines of a program say how to run it and what it does.
 * {@code -Datto.files.image=target/ores-aot} runs them with that native executable.
 */
@DisabledOnOs(OS.WINDOWS)
final class SharedFileProgramsTest {
    private static final Path PROGRAMS = Path.of("tests/files_v1").toAbsolutePath();

    private record Header(List<String> flags, List<String> before, List<String> after, List<String> order,
            List<String> never, List<String> says, String expect, String stop, int exit) {
        static Header read(Path program) throws Exception {
            List<String> flags = new ArrayList<>(), before = new ArrayList<>(), after = new ArrayList<>(),
                    order = new ArrayList<>(), never = new ArrayList<>(), says = new ArrayList<>();
            String expect = null, stop = null;
            int exit = 42;
            for (String line : Files.readAllLines(program)) {
                if (!line.startsWith("// ")) break;
                int colon = line.indexOf(": ");
                if (colon < 0) continue;
                String value = line.substring(colon + 2);
                switch (line.substring(3, colon)) {
                    case "flags" -> flags.add(value);
                    case "before" -> before.add(value);
                    case "after" -> after.add(value);
                    case "order" -> order.addAll(List.of(value.split(" \\| ")));
                    case "never" -> never.add(value);
                    case "says" -> says.add(value);
                    case "expect" -> expect = value;
                    case "stop" -> stop = value;
                    case "exit" -> exit = Integer.parseInt(value);
                    default -> { }
                }
            }
            if (flags.isEmpty()) flags.add("");
            return new Header(flags, before, after, order, never, says, expect, stop, exit);
        }
    }

    @TestFactory
    Stream<DynamicTest> programs() throws Exception {
        List<DynamicTest> tests = new ArrayList<>();
        for (String kind : List.of("pass", "reject")) {
            try (Stream<Path> files = Files.list(PROGRAMS.resolve(kind))) {
                for (Path program : files.sorted().toList()) {
                    Header header = Header.read(program);
                    for (String flags : header.flags()) {
                        tests.add(DynamicTest.dynamicTest((kind + "/" + program.getFileName() + " " + flags).strip(),
                                () -> run(program, header, flags, kind.equals("reject"))));
                    }
                }
            }
        }
        assertEquals(15, tests.size());
        return tests.stream();
    }

    private static void run(Path program, Header header, String flags, boolean reject) throws Exception {
        Path folder = Files.createTempDirectory("atto-files-v1-");
        Path errors = Files.createTempFile("atto-files-v1-", ".err");
        try {
            for (String command : header.before()) shell(folder, command);
            String image = System.getProperty("atto.files.image");
            List<String> command = new ArrayList<>(image != null ? List.of(Path.of(image).toAbsolutePath().toString()) : List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED", "-Dpolyglot.engine.WarnInterpreterOnly=false",
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    "dev.oreslang.launcher.OresMain"));
            // Both look for the thread library here, and a native executable takes -D options too.
            command.add(1, "-Djava.library.path=" + Path.of("target", "native").toAbsolutePath());
            if (!flags.isEmpty()) command.addAll(List.of(flags.split(" ")));
            command.add(program.toString());
            Process process = new ProcessBuilder(command).directory(folder.toFile())
                    .redirectError(errors.toFile()).start();
            process.getOutputStream().close();
            StringBuilder out = new StringBuilder();
            try (BufferedReader lines = process.inputReader()) {
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    out.append(line).append('\n');
                    // Process.destroy() would also close the output that is read here.
                    if (line.equals(header.stop())) process.toHandle().destroy();
                }
            }
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "the program does not end");
            String said = out + Files.readString(errors);
            if (reject) {
                assertTrue(process.exitValue() != 0 && process.exitValue() != 42, said);
                assertTrue(said.contains(header.expect()), said);
                return;
            }
            assertEquals(header.exit(), process.exitValue(), said);
            int from = 0;
            for (String line : header.order()) {
                int at = ("\n" + out).indexOf("\n" + line + "\n", from);
                assertTrue(at >= 0, () -> "no line '" + line + "' in its place:\n" + said);
                from = at + 1;
            }
            for (String text : header.never()) assertTrue(!out.toString().contains(text), said);
            for (String text : header.says()) assertTrue(said.contains(text), said);
            for (String check : header.after()) shell(folder, check);
        } finally {
            shell(folder.getParent(), "rm -rf " + folder + " " + errors);
        }
    }

    private static void shell(Path folder, String command) throws Exception {
        Process process = new ProcessBuilder("bash", "-e", "-c", command).directory(folder.toFile())
                .redirectErrorStream(true).start();
        String said = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), command + "\n" + said);
    }
}
