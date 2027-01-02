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

    private CompiledActorGuest(ActorRuntime runtime, OresTimers timers, SharedCodeImageStore images,
                               List<ActorDescriptor> descriptors, CompiledControl control, PrintStream stdout, PrintStream stderr) {
        this.runtime = runtime;
        this.timers = timers;
        this.stdout = stdout;
        this.stderr = stderr;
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

    public static int run(String[] arguments, List<ActorDescriptor> actors, Main main) throws Exception {
        return run(arguments, actors, main, utf8(FileDescriptor.out), utf8(FileDescriptor.err));
    }

    private static PrintStream utf8(FileDescriptor descriptor) {
        return new PrintStream(new FileOutputStream(descriptor), false, StandardCharsets.UTF_8);
    }

    static int run(String[] arguments, List<ActorDescriptor> descriptors, Main main,
                   PrintStream stdout, PrintStream stderr) throws Exception {
        for (String argument : arguments)
            if (!CompiledControl.isOption(argument)) throw new IllegalArgumentException("unknown option " + argument);
        // Printing and starting its own actors is all that such a program can do.
        IsolatePolicy policy = new IsolatePolicy(
                Set.of(IsolatePolicy.Capability.STDOUT, IsolatePolicy.Capability.ACTOR_SPAWN,
                        IsolatePolicy.Capability.SHARED_MEMORY),
                512L * 1024 * 1024, 8192, Duration.ofMinutes(10), false);
        try (SharedCodeImageStore images = new SharedCodeImageStore(); OresVM vm = OresVM.create(Runnable::run);
             OresTimers timers = new OresTimers(vm.nioReadiness());
             CompiledControl control = CompiledControl.open(List.of(arguments), main.getClass())) {
            ActorRuntime runtime = vm.createActorRuntime(policy, ActorRuntime.DispatcherConfig.defaults(),
                    ActorRuntime.TurnExecutor.direct());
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
        Registration actor = actors.get(name);
        if (actor == null) throw new IllegalArgumentException("unknown compiled actor " + name);
        if (actor.cohort() != null) return actor.cohort().spawn(List.of(arguments));
        return runtime.spawnProgramActor(actor.kind(), actor.code(), name, List.of(arguments), Map.of());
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

    /** One whole line, in the order of the calls. A reader that is slow slows its writers down. */
    public void println(String text) {
        synchronized (stdout) {
            stdout.print(text + "\n");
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
