package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.NativeThreads;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Runs the thread programs of atto-spec chapter 30. A comment in each program says
 * how many threads it may run and what it must print, return or be refused with.
 */
@Timeout(120)
final class NativeThreadGuestTest {
    private static final String CARRIERS = "ores.runtime.actor.max-carriers";
    private static final Path PROGRAMS = Path.of("src/test/resources/fixtures/threads-v1");

    static Stream<String> accepted() throws Exception { return programs("pass"); }
    static Stream<String> refused() throws Exception { return programs("reject"); }

    private static Stream<String> programs(String folder) throws Exception {
        try (var files = Files.list(PROGRAMS.resolve(folder))) {
            return files.map(file -> folder + "/" + file.getFileName()).sorted().toList().stream()
                    .filter(name -> header(name, "stop") == null);
        }
    }

    /** The value of a comment like {@code // exit: 42}, or null. */
    private static String header(String program, String name) {
        try {
            var found = Pattern.compile("(?m)^// " + name + ": *(.*)$").matcher(Files.readString(PROGRAMS.resolve(program)));
            return found.find() ? found.group(1).strip() : null;
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private static String flag(String program, String name, String fallback) {
        String flags = header(program, "flags");
        var found = Pattern.compile(name + " (\\d+)").matcher(flags == null ? "" : flags);
        return found.find() ? found.group(1) : fallback;
    }

    private static String threads(String program) { return flag(program, "--threads", "0"); }

    /** Sets the property, or clears it for null, and gives what undoes that. */
    private static AutoCloseable property(String name, String value) {
        String before = value == null ? System.clearProperty(name) : System.setProperty(name, value);
        return () -> {
            if (before == null) System.clearProperty(name);
            else System.setProperty(name, before);
        };
    }

    /** What the program printed, and then its exit status. */
    private static String run(String program) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var threads = property(NativeThreads.LIMIT_PROPERTY, threads(program));
                var carriers = property(CARRIERS, flag(program, "--carriers", null))) {
            var result = LinkedProgramRunner.runWithExitStatus(PROGRAMS.resolve(program),
                    IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.THREAD_CREATE),
                    ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
            return out.toString(StandardCharsets.UTF_8) + "exit " + result.exitStatus();
        }
    }

    @ParameterizedTest @MethodSource("accepted")
    void programRuns(String program) throws Exception {
        String says = header(program, "says");
        if (says != null) {
            var failure = assertThrows(RuntimeException.class, () -> run(program));
            assertTrue(failure.getMessage().contains(says), failure::getMessage);
            return;
        }
        String exit = header(program, "exit"), order = header(program, "order");
        String got = run(program);
        String end = "exit " + (exit == null ? "42" : exit);
        if (order != null) assertEquals(order.replace(" | ", "\n") + "\n" + end, got);
        else assertTrue(got.endsWith(end), got);
    }

    @ParameterizedTest @MethodSource("refused")
    void programIsRefused(String program) {
        var failure = assertThrows(RuntimeException.class, () -> run(program));
        assertTrue(failure.getMessage().contains(header(program, "expect")), failure::getMessage);
    }

    /** SIGTERM does not wait for a thread, neither while the program runs nor after its main has returned. */
    @ParameterizedTest @ValueSource(strings = {"pass/long-thread.atto", "pass/left-thread.atto"})
    void aSignalEndsTheProgramAtOnce(String program) throws Exception {
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                "dev.oreslang.launcher.OresMain", "--threads=" + threads(program),
                PROGRAMS.resolve(program).toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var out = process.inputReader()) {
            assertEquals(header(program, "stop"), out.readLine());
            process.destroy();
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "the program must not wait for its thread");
            assertEquals(Integer.parseInt(header(program, "exit")), process.exitValue());
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void hostsGrantThreadsExplicitly() throws Exception {
        String source = "fnc work(int n): int { return n; }\n"
                + "pub susp fnc main(): int { return await thread.create(work, 42).run().join(); }\n";
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            var failure = assertThrows(org.graalvm.polyglot.PolyglotException.class,
                    () -> context.eval(org.graalvm.polyglot.Source.newBuilder("ores", source, "main.atto").build()));
            assertTrue(failure.getMessage().contains("THREAD_CREATE"), failure::getMessage);
        }
    }

    /** A host that closes the context does not wait for a thread that computes. */
    @Test
    void closingTheContextEndsItsThreads() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var out = new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] bytes, int from, int count) {
                super.write(bytes, from, count);
                if (toString(StandardCharsets.UTF_8).contains("started")) started.countDown();
            }
        };
        var limit = property(NativeThreads.LIMIT_PROPERTY, "2");
        Context context = IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.THREAD_CREATE)
                .restrictedContextBuilder().out(out).build();
        try {
            var source = org.graalvm.polyglot.Source.newBuilder("ores",
                    Files.readString(PROGRAMS.resolve("pass/long-thread.atto")), "main.atto").build();
            var host = Thread.ofPlatform().daemon().start(() -> {
                try { context.eval(source); } catch (RuntimeException ended) { /* the context was closed */ }
            });
            assertTrue(started.await(30, TimeUnit.SECONDS), "the program must start its thread");
            cancel(context);
            host.join(20_000);
            assertFalse(host.isAlive());
            assertTrue(Thread.getAllStackTraces().keySet().stream().noneMatch(thread -> thread.getName().equals("thread")),
                    "no thread of the program is left");
        } finally {
            cancel(context);
            limit.close();
        }
    }

    private static void cancel(Context context) {
        try {
            context.close(true);
        } catch (org.graalvm.polyglot.PolyglotException internal) {
            // With assertions on, Truffle fails one of its own when any running program is
            // cancelled, also one without threads.
            assertEquals("java.lang.AssertionError", internal.getMessage());
        }
    }
}
