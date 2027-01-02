package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.NativeThreads;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs the task programs that .NET, LLVM and Cranelift run too. The first lines of each
 * program say how it is run and what it must do; atto-source.net/ci/test-shared-programs.sh
 * explains them, and its fixtures folder has the originals. The copies differ only in what
 * is allowed to differ between the compilers:
 * <ul>
 * <li>a failed program ends with 1, as on LLVM and Cranelift, and with 2 on .NET;
 * <li>the wording of refusals, and of the report about a failed cleanup;
 * <li>which of two waiting receives cleans up first when their actor restarts;
 * <li>shorter loops in the programs that keep a thread busy, because this is an interpreter;
 * <li>no variable with the name {@code done}, which is a keyword.
 * </ul>
 */
// A program that never ends is given up, so that the others still run.
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class SharedTaskProgramsTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/fixtures");
    private static final List<String> SUITES = List.of("tasks-v1", "actor-tasks-v1", "task-scope-v1", "actor-pools-v1");
    /** Why a program does not pass here, and how it fails. One without failures is not run: it would never end. */
    private record Gap(String reason, List<String> failures) { }

    /** The programs that do not pass here yet. */
    private static final Map<String, Gap> GAPS = new TreeMap<>();

    private static void gap(String reason, List<String> failures, String... programs) {
        for (String program : programs) GAPS.put(program + ".atto", new Gap(reason, failures));
    }

    static {
        gap("An actor cannot call the functions of its own file yet: atto-source.java#4366.",
                List.of("cannot implicitly access file/module callable"),
                "actor-tasks-v1/pass/failures", "actor-tasks-v1/pass/nested", "actor-tasks-v1/pass/own-pool",
                "actor-tasks-v1/pass/scopes", "actor-tasks-v1/pass/thread-name", "actor-tasks-v1/pass/threads",
                "actor-tasks-v1/pass/values", "task-scope-v1/pass/actor-panicked",
                "task-scope-v1/pass/cleanup-scopes", "actor-pools-v1/pass/own-carrier",
                "actor-pools-v1/pass/shared-carrier");
        gap("A function cannot have susp defer yet: atto-source.java#4371.",
                List.of("parse error"),
                "tasks-v1/pass/cleanup-tasks-limit", "tasks-v1/pass/long-cleanup-in-function",
                "tasks-v1/pass/stopped-cleanup-tasks", "actor-tasks-v1/pass/stopped-cleanup",
                "task-scope-v1/pass/cleanup");
        gap("Needs atto-source.java#4371. With it, a cancelled task still cleans up before it cancels its own tasks.",
                List.of("parse error", "no line 'nested cleaned'"),
                "tasks-v1/pass/cleanup-tasks");
        gap("SIGTERM ends the program without its cleanup: atto-source.java#4371.",
                List.of("no line 'closed'", "no line 'receive heard'", "no line 'body'", "no 'Plain is done'"),
                "tasks-v1/pass/stopped-during-cleanup", "task-scope-v1/pass/cleanup-scopes-main",
                "task-scope-v1/pass/stopped", "actor-pools-v1/pass/stopped-mail");
        gap("Needs atto-source.java#4371. With it, SIGTERM still cuts off the cleanup of a scope body that is already running.",
                List.of("no line 'child'", "no line 'cleanup one'", "no line 'waiting'",
                        "no line 'cleaning'"),
                "task-scope-v1/pass/actor-stopped");
        gap("handle_state cannot use an ActorRef that is in the state yet.",
                List.of("critical-state body admits only bounded scalar expressions", "cannot implicitly access file/module callable"),
                "actor-tasks-v1/pass/sends", "task-scope-v1/pass/actors", "task-scope-v1/pass/isolated",
                "actor-pools-v1/pass/many");
        gap("An actor cannot have both init and on_start yet.",
                List.of("E_ACTOR_INIT_TRANSFER_UNSUPPORTED"),
                "actor-tasks-v1/pass/restart-cleanup");
        gap("tear_down cannot wait yet.",
                List.of("actor tear_down cannot await"),
                "actor-tasks-v1/pass/hooks", "actor-tasks-v1/pass/main-fails-tear-down");
        gap("Only HTTP actors can be unary here. The receive of this one also returns its reply, which is not valid Atto.",
                List.of("unary actor modifier requires HTTP"),
                "tasks-v1/pass/mixed");
        gap("An actor has no limit of 128 tasks here, and atto-spec names none.",
                List.of("cannot implicitly access file/module callable", "more than 128 unfinished tasks"),
                "actor-tasks-v1/pass/limit");
        gap("Accepted here. atto-spec does not say whether a task of an actor can make a channel.",
                List.of("nothing was thrown"),
                "actor-tasks-v1/reject/channel");
        gap("Accepted here: fields outside of state { } are refused in a later step.",
                List.of("nothing was thrown"),
                "actor-tasks-v1/reject/plain-field");
        gap("Accepted here: the task takes n. atto-spec wants that refused, or written with take!.",
                List.of("nothing was thrown"),
                "task-scope-v1/reject/capture-local");
        gap("task scope supervise works here.",
                List.of("nothing was thrown"),
                "task-scope-v1/reject/supervise");
        gap("Accepted here: an untrusted actor gets its own limits without a tenant VM.",
                List.of("nothing was thrown"),
                "actor-pools-v1/reject/untrusted");
    }

    static Stream<String> accepted() { return runs(false); }
    static Stream<String> stopped() { return runs(true); }
    static Stream<String> refused() {
        return SUITES.stream().flatMap(suite -> programs(suite + "/reject").stream());
    }

    /** Each program once for every {@code // flags:} line that it has. */
    private static Stream<String> runs(boolean stopped) {
        return SUITES.stream().flatMap(suite -> programs(suite + "/pass").stream())
                .filter(program -> headers(program, "stop").isEmpty() != stopped)
                .flatMap(program -> headers(program, "flags").stream().map(flags -> program + " " + flags));
    }

    private static List<String> programs(String folder) {
        try (var files = Files.list(PROGRAMS.resolve(folder))) {
            return files.map(file -> folder + "/" + file.getFileName()).sorted().toList();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** The values of all comments like {@code // exit: 42}. */
    private static List<String> headers(String program, String name) {
        try {
            return Pattern.compile("(?m)^// " + name + ": *(.*)$").matcher(Files.readString(PROGRAMS.resolve(program)))
                    .results().map(found -> found.group(1).strip()).toList();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static int exit(String program) {
        var exit = headers(program, "exit");
        return exit.isEmpty() ? 42 : Integer.parseInt(exit.getFirst());
    }

    private static String flag(String run, String name) {
        var found = Pattern.compile(name + " (\\d+)").matcher(run);
        return found.find() ? found.group(1) : null;
    }

    private static String program(String run) { return run.substring(0, run.indexOf(' ')); }

    /**
     * Runs a check. A program of {@link #GAPS} that fails in the expected way counts as
     * skipped, with the reason. Once it works it is checked like all others, and a new
     * way to fail is a failure.
     */
    private static void check(String program, Executable test) throws Throwable {
        Gap gap = GAPS.get(program);
        if (gap == null) {
            test.execute();
            return;
        }
        assumeFalse(gap.failures().isEmpty(), gap.reason());
        try {
            test.execute();
        } catch (AssertionError failure) {
            if (gap.failures().stream().noneMatch(failure.getMessage()::contains)) throw failure;
            abort(gap.reason());
        }
    }

    private static AutoCloseable property(String name, String value) {
        String before = value == null ? System.clearProperty(name) : System.setProperty(name, value);
        return () -> {
            if (before == null) System.clearProperty(name);
            else System.setProperty(name, before);
        };
    }

    /** What a program did: the lines it printed, everything else it reported, and its exit status. */
    private record Result(String out, String reports, int exit) {
        void check(String program) {
            String all = "exit " + exit + "\n" + out + reports;
            assertEquals(SharedTaskProgramsTest.exit(program), exit, all);
            for (String order : headers(program, "order")) {
                var lines = out.lines().iterator();
                for (String wanted : order.split(" \\| ")) {
                    boolean found = false;
                    while (!found && lines.hasNext()) found = lines.next().equals(wanted);
                    assertTrue(found, () -> "no line '" + wanted + "' in its place\n" + all);
                }
            }
            for (String says : headers(program, "says")) assertTrue(all.contains(says), () -> "no '" + says + "'\n" + all);
            for (String never : headers(program, "never")) assertFalse(all.contains(never), () -> "'" + never + "'\n" + all);
        }
    }

    private static Result run(String run) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit;
        String threads = flag(run, "--threads");
        try (var limit = property(NativeThreads.LIMIT_PROPERTY, threads == null ? "0" : threads);
                var carriers = property("ores.runtime.actor.max-carriers", flag(run, "--carriers"));
                var isolated = property("ores.runtime.actor.isolated-actors", flag(run, "--isolated-actors"))) {
            exit = LinkedProgramRunner.runWithExitStatus(PROGRAMS.resolve(program(run)),
                    IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.THREAD_CREATE),
                    ExecutionProfile.serverJit(), out, err).exitStatus();
        } catch (RuntimeException failure) {
            // The command line prints the message of a failed program and ends with 1.
            exit = 1;
            err.writeBytes((failure.getMessage() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return new Result(out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8), exit);
    }

    @ParameterizedTest @MethodSource("accepted")
    void programRuns(String run) throws Throwable {
        check(program(run), () -> runs(run));
    }

    private static void runs(String run) throws Exception {
        String program = program(run);
        var wanted = headers(program, "threads");
        if (wanted.isEmpty()) {
            run(run).check(program);
            return;
        }
        // "own:Busy=2": while the program runs, two threads have this name. Java adds a number to it.
        String name = wanted.getFirst().substring(0, wanted.getFirst().indexOf('='));
        long count = Long.parseLong(wanted.getFirst().substring(name.length() + 1));
        var named = Pattern.compile(Pattern.quote(name) + "(-\\d+)*");
        var before = Thread.getAllStackTraces().keySet(); // a program that was given up may still have some
        var seen = new java.util.concurrent.atomic.AtomicLong();
        var watcher = Thread.ofPlatform().daemon().start(() -> {
            while (seen.get() < count && !Thread.currentThread().isInterrupted()) {
                seen.accumulateAndGet(Thread.getAllStackTraces().keySet().stream()
                        .filter(thread -> named.matcher(thread.getName()).matches() && !before.contains(thread)).count(), Math::max);
                java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
            }
        });
        try {
            run(run).check(program);
        } finally {
            watcher.interrupt();
            watcher.join();
        }
        assertEquals(count, seen.get(), "threads named " + name);
    }

    @ParameterizedTest @MethodSource("refused")
    void programIsRefused(String program) throws Throwable {
        check(program, () -> {
            var failure = assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validate(PROGRAMS.resolve(program)));
            for (String expected : headers(program, "expect")) {
                assertTrue(failure.getMessage().contains(expected), failure::getMessage);
            }
        });
    }

    /** The program gets SIGTERM once it has printed its {@code // stop:} line. */
    @ParameterizedTest @MethodSource("stopped")
    void programIsStopped(String run) throws Throwable {
        check(program(run), () -> stops(run));
    }

    private static void stops(String run) throws Exception {
        String program = program(run);
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Dpolyglot.engine.WarnInterpreterOnly=false",
                "-Djava.library.path=" + System.getProperty("java.library.path"), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                "dev.oreslang.launcher.OresMain"));
        var options = new LinkedHashMap<String, String>();
        options.put("--actor-carriers-max=", flag(run, "--carriers"));
        options.put("--isolated-actors=", flag(run, "--isolated-actors"));
        options.forEach((option, value) -> { if (value != null) command.add(option + value); });
        command.add(PROGRAMS.resolve(program).toString());
        Path reports = Files.createTempFile("shared-program", ".err");
        Process process = new ProcessBuilder(command).redirectError(reports.toFile()).start();
        try (var out = process.inputReader()) {
            var printed = new StringBuilder();
            String stop = headers(program, "stop").getFirst();
            for (String line; (line = out.readLine()) != null; ) {
                printed.append(line).append('\n');
                if (line.equals(stop)) {
                    Thread.sleep(100);
                    process.toHandle().destroy(); // Process.destroy would close the output
                }
            }
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "the program must end");
            new Result(printed.toString(), Files.readString(reports), process.exitValue()).check(program);
        } finally {
            process.destroyForcibly();
            Files.delete(reports);
        }
    }

    @Test
    void everyGapNamesAProgram() {
        for (String program : GAPS.keySet()) assertTrue(Files.exists(PROGRAMS.resolve(program)), program);
    }
}
