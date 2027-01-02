package dev.oreslang.runtime;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Runs a directly compiled program with ordinary actors. It has no parser, syntax tree or interpreter.
 *
 * <p>With {@code --actor-control-service=NAME} or {@code --actor-control-socket=PATH} the thread that started the
 * program also serves {@code atto-deploy}, which can then change the code of each type of actor while it runs.</p>
 */
public final class CompiledActorGuest {
    @FunctionalInterface
    public interface Installer {
        CompiledActorCode install(SharedCodeImageStore store, CompiledActorGuest host);
    }
    @FunctionalInterface
    public interface Main { CompiledFrame start(CompiledActorGuest host) throws Exception; }

    public record ActorDescriptor(String name, ActorRuntime.ActorKind kind, Installer installer) {
        public ActorDescriptor {
            Objects.requireNonNull(name);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(installer);
        }
    }

    /** @param cohort null unless an operator can change the code of its actors */
    private record Registration(ActorRuntime.ActorKind kind, CompiledActorCode code, CompiledActorCohortV1 cohort) { }

    private final ActorRuntime runtime;
    private final OresTimers timers;
    private final PrintStream stdout, stderr;
    private final Map<String, Registration> actors = new LinkedHashMap<>();
    private volatile boolean actorEnded, programEnded;

    private CompiledActorGuest(ActorRuntime runtime, OresTimers timers, PrintStream stdout, PrintStream stderr) {
        this.runtime = runtime;
        this.timers = timers;
        this.stdout = stdout;
        this.stderr = stderr;
    }

    private CompiledActorGuest(ActorRuntime runtime, OresTimers timers, SharedCodeImageStore images,
                               List<ActorDescriptor> descriptors, CompiledControl control, PrintStream stdout, PrintStream stderr) {
        this(runtime, timers, stdout, stderr);
        for (ActorDescriptor descriptor : descriptors) {
            var code = Objects.requireNonNull(descriptor.installer().install(images, this));
            if (!code.codeImage().compiled()) throw new IllegalArgumentException("a compiled program needs compiled actors");
            var cohort = control == null ? null : new CompiledActorCohortV1(runtime, images, this, descriptor.name(), descriptor.kind(),
                    code, control.drain(), control.cancels());
            if (actors.putIfAbsent(descriptor.name(), new Registration(descriptor.kind(), code, cohort)) != null)
                throw new IllegalArgumentException("two actors with the name " + descriptor.name());
        }
        if (control != null) control.setTrial(runtime);
        // Every name is known now, which a stored version needs.
        if (control != null) actors.forEach((name, actor) -> control.offer(name, name, actor.cohort()));
    }

    /** @param mainCode the SHA-256 of the code outside the actors, as the compiler prints it */
    public static int run(String[] arguments, List<ActorDescriptor> actors, Main main, String mainCode) throws Exception {
        return run(arguments, actors, main, mainCode, utf8(FileDescriptor.out), utf8(FileDescriptor.err));
    }

    /** Host entry for a suspending scalar program with no actor declarations.
     * Keep the full Atto int until the CLI converts it to an exit status. */
    public static long runScalar(Main main) throws Exception {
        return runScalar(new String[0], main);
    }

    public static long runScalar(String[] arguments, Main main) throws Exception {
        var scheduling = CompiledScheduling.parse(arguments);
        if (!scheduling.remaining().isEmpty()) throw new IllegalArgumentException("guest arguments unsupported");
        if (OresScheduler.current() != null || ActorRuntime.inActorExecution())
            throw new IllegalStateException("a carrier cannot block on a second program");
        try (OresVM vm = OresVM.createCompiled(null, null, scheduling);
             OresTimers timers = new OresTimers(vm.nioReadiness())) {
            ActorRuntime runtime = vm.createActorRuntime(IsolatePolicy.strictFaas(),
                    ActorRuntime.DispatcherConfig.defaults(), ActorRuntime.TurnExecutor.direct());
            scheduling.reportTo(System.err, vm);
            var host = new CompiledActorGuest(runtime, timers, System.out, System.err);
            var root = vm.rootScheduler().startTracked(new CompiledFrame.Driver(runtime, main.start(host)));
            try {
                return (long) root.result().get();
            } catch (InterruptedException interrupted) {
                root.cancel("program host interrupted");
                throw interrupted;
            } catch (java.util.concurrent.ExecutionException failure) {
                Throwable cause = OresFuture.unwrap(failure);
                if (cause instanceof Exception exception) throw exception;
                if (cause instanceof Error error) throw error;
                throw failure;
            } finally {
                // Leave the VM and its timer driver alive through child and
                // root cleanup, even if the host was interrupted during a wait.
                root.getDone().join();
            }
        }
    }

    private static PrintStream utf8(FileDescriptor descriptor) {
        return new PrintStream(new FileOutputStream(descriptor), false, StandardCharsets.UTF_8);
    }

    static int run(String[] arguments, List<ActorDescriptor> descriptors, Main main, String mainCode,
                   PrintStream stdout, PrintStream stderr) throws Exception {
        var scheduling = CompiledScheduling.parse(arguments);
        scheduling.rejectSingleThreadedActors();
        for (String argument : scheduling.remaining())
            if (!CompiledControl.isOption(argument)) throw new IllegalArgumentException("unknown option " + argument);
        if (!descriptors.isEmpty()) ActorNativeArena.requireCompiledStorage();
        var layout = JavaPoolReceipt.Layout.read(System.getenv());
        return JavaPoolReceipt.observe(layout, receipt -> runActors(scheduling, layout, receipt,
                descriptors, main, mainCode, stdout, stderr));
    }

    private static int runActors(CompiledScheduling scheduling, JavaPoolReceipt.Layout layout, JavaPoolReceipt receipt,
            List<ActorDescriptor> descriptors, Main main, String mainCode,
            PrintStream stdout, PrintStream stderr) throws Exception {
        // Printing and starting its own actors is all that such a program can do.
        IsolatePolicy policy = new IsolatePolicy(
                Set.of(IsolatePolicy.Capability.STDOUT, IsolatePolicy.Capability.ACTOR_SPAWN,
                        IsolatePolicy.Capability.SHARED_MEMORY),
                512L * 1024 * 1024, 8192, Duration.ofMinutes(10), false);
        try (SharedCodeImageStore images = new SharedCodeImageStore();
             OresVM vm = OresVM.createCompiled(layout, receipt, scheduling);
             OresTimers timers = new OresTimers(vm.nioReadiness());
             CompiledControl control = CompiledControl.open(scheduling.remaining(), main.getClass())) {
            if (control != null) control.mainCode(mainCode);
            ActorRuntime runtime = vm.createActorRuntime(policy, scheduling.actorConfig(layout),
                    ActorRuntime.TurnExecutor.direct());
            scheduling.reportTo(stderr, vm);
            CompiledActorGuest host = new CompiledActorGuest(runtime, timers, images, descriptors, control, stdout, stderr);
            long status;
            try {
                var result = vm.rootScheduler().start(new CompiledFrame.Driver(runtime, main.start(host)));
                while (control != null && !result.isDone()) control.poll(20);
                status = result.get() == null ? 0 : (long) result.get();
            } catch (java.util.concurrent.ExecutionException failure) {
                host.programEnded = true;
                stderr.println("main failed: " + text(OresFuture.unwrap(failure)));
                return 1;
            }
            // The actors go on until nothing is left to do, for as long as it takes.
            runtime.awaitProgramQuiet(control == null ? null : () -> control.poll(0));
            runtime.drainLinkedExit();
            host.programEnded = true;
            if (control != null && status == 0 && !host.actorEnded) control.confirm();
            if (stdout.checkError()) return 1;
            // As in native programs: an actor that could not be restarted makes the program fail.
            return host.actorEnded && status == 0 ? 2 : Math.toIntExact(status);
        } finally {
            stdout.flush();
            stderr.flush();
        }
    }

    public ActorRuntime.ActorRef<Object> spawn(String name, Object... arguments) {
        return spawn(name, List.of(arguments), false, null);
    }

    /** Explicit supervision always uses the VM's managed workers group, also during live deployment. */
    public ActorRuntime.ActorRef<Object> spawnWorker(String name, Integer mailboxCapacity, Object... arguments) {
        return spawn(name, List.of(arguments), true, mailboxCapacity);
    }

    private ActorRuntime.ActorRef<Object> spawn(String name, List<Object> arguments, boolean workers, Integer mailboxCapacity) {
        Registration actor = actors.get(name);
        if (actor == null) throw new IllegalArgumentException("unknown compiled actor " + name);
        if (actor.cohort() != null) return actor.cohort().spawn(arguments, workers, mailboxCapacity);
        return workers ? runtime.spawnWorkersCodeActor(actor.kind(), actor.code(), name, arguments, mailboxCapacity)
                : runtime.spawnProgramActor(actor.kind(), actor.code(), name, arguments, Map.of());
    }

    /** Refuses code that names an actor which this program does not have, or has with other values. */
    void requireActors(CompiledActorCode code) {
        code.uses().forEach((name, signature) -> {
            Registration actor = actors.get(name);
            if (actor == null) throw new IllegalArgumentException("it uses actor " + name + ", which this program does not have");
            if (!actor.code().signature().equals(signature))
                throw new IllegalArgumentException("it uses actor " + name + " as " + signature + ", and this program has " + actor.code().signature());
        });
    }

    /** A compiled task begins where it was created. The immediate caller takes
     * its handle and joins the child through CompiledFrame.awaitTask. */
    public TaskHandle<Object> startTask(CompiledFrame child) {
        var driver = new CompiledFrame.Driver(runtime, child);
        return ActorRuntime.inActorExecution()
                ? runtime.startTrackedActorTask(driver)
                : OresScheduler.requireCurrent().startTracked(driver);
    }

    /** Runs a receive that can wait. Until it ends, a serial actor takes no other message. */
    public void receive(CompiledFrame receive) {
        var result = runtime.startActorReceiveTask(new CompiledFrame.Driver(runtime, receive));
        runtime.ownCurrentActorFuture(result);
        runtime.suspendCurrentUserMailboxUntil(result);
    }

    public OresScheduler.Step<Object> sleep(long millis) {
        if (millis < 0 || millis > 86_400_000L) throw new IllegalArgumentException("sleep milliseconds must be 0..86400000");
        return OresScheduler.sleepNanos(timers, TimeUnit.MILLISECONDS.toNanos(millis));
    }

    /** {@code stop! actor}: it handles what it has received, and then ends. */
    public void stop(ActorRuntime.ActorRef<Object> actor) { runtime.gracefulStop(actor); }

    public void emit(Object value) { runtime.emitCurrentActorOutput(value); }

    public void end() { runtime.endCurrentActor(); }

    /** One whole line, in the order of the calls. A reader that is slow slows its writers down. */
    public void println(String text) { write(text + "\n"); }

    public void write(String text) {
        synchronized (stdout) {
            stdout.print(text);
            stdout.flush();
        }
    }

    public void reportFailure(String actor, Throwable failure, boolean restarts) {
        // The end of the program stops what still waits; that is no failure of an actor.
        if (programEnded) return;
        if (!restarts) actorEnded = true;
        synchronized (stderr) {
            stderr.print("actor " + actor + (restarts ? " restarted" : " ended") + " after a failure: " + text(failure) + "\n");
            stderr.flush();
        }
    }

    /** What became of an actor whose new version is on trial. */
    void reportTrial(String actor, String what) {
        if (programEnded) return;
        synchronized (stderr) {
            stderr.print("actor " + actor + what + "\n");
            stderr.flush();
        }
    }

    private static String text(Throwable failure) {
        return failure instanceof GuestOrdinaryThrow guest ? guest.error().message() : failure.getMessage();
    }

    /** {@code throw!} */
    public static RuntimeException thrown(GuestErrorValue error) { return GuestOrdinaryThrow.sourceRethrow(error); }
    /** {@code panic!} */
    public static RuntimeException panic(GuestErrorValue error) { return new CompiledPanic(error.message()); }
    /** Makes a statement of an expression without a result. */
    public static void done(Object nothing) { }
}
