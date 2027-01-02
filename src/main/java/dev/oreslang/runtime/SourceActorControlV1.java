package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Lets {@code atto-deploy} change the HTTP workers of a program that runs from
 * source, as {@link CompiledHttpGuest} does for a compiled one. The launcher
 * opens it for {@code --actor-control-socket=PATH}.
 *
 * <p>The image is then an {@code .atto} file of its own that defines the same
 * actor. It is checked and linked into the running program, and its workers are
 * switched one at a time. A linked version stays in memory until the program
 * ends.</p>
 */
public final class SourceActorControlV1 implements AutoCloseable {
    /** Checks the file against its SHA-256 and links it. Called on the control thread. */
    interface Linker { ActorRuntime.ActorCodeExecutor link(Path file, String sha256) throws IOException; }

    /** The only host thread, besides the one that runs the program, that may enter its context. */
    private static final class ControlThread extends Thread {
        ControlThread(Runnable body) {
            super(body, "ores-actor-control");
            setDaemon(true);
        }
    }

    public static boolean isControlThread(Thread thread) { return thread instanceof ControlThread; }

    private final AttoDeployEndpointV1 endpoint;
    private final Thread thread = new ControlThread(this::serve);
    private volatile boolean stopped;

    private SourceActorControlV1(AttoDeployEndpointV1 endpoint) { this.endpoint = endpoint; }

    /** Call before the program runs, so that each pool is offered before its first worker. */
    static SourceActorControlV1 open(Path socket, NativeHttp http, Linker linker) throws IOException {
        var control = new SourceActorControlV1(AttoDeployEndpointV1.open(socket));
        http.poolOpened = pool -> AttoPoolDeployTargetV1.offer(control.endpoint, pool, new AttoPoolDeployTargetV1(pool,
                (file, sha256) -> new ActorImageV1.Loaded(sha256, pool.actorType(), linker.link(file, sha256)),
                AttoPoolDeployTargetV1.DRAIN));
        control.thread.start();
        return control;
    }

    private void serve() {
        try {
            while (!stopped) endpoint.poll(50);
        } catch (IOException | RuntimeException failure) {
            System.err.println("actor control stopped: " + failure); // the program itself goes on
        }
    }

    @Override public void close() throws IOException {
        stopped = true;
        boolean interrupted = false;
        while (true) {
            try { thread.join(); break; }
            catch (InterruptedException stop) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
        endpoint.close();
    }
}
