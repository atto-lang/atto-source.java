package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;
import dev.oreslang.runtime.deploy.AttoDeployTargetV1;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Serves {@code atto-deploy} in a compiled program, on the thread that started
 * it, while that thread has nothing else to do.
 */
final class CompiledControl implements AutoCloseable {
    private static final String SOCKET = "--actor-control-socket=", SERVICE = "--actor-control-service=", STORE = "--actor-control-store=",
            TRUST = "--actor-control-trust=", DRAIN = "--actor-drain-ms=", LATE = "--actor-drain-policy=",
            TRIAL_RECEIVES = "--actor-trial-receives=", TRIAL_TIME = "--actor-trial-ms=";
    private static final Duration CONFIRM = Duration.ofSeconds(10);
    private static final long PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    private final AttoDeployEndpointV1 endpoint;
    private final Duration drain;
    private final boolean cancels;
    private final int trialReceives;
    private final Duration trialTime;
    private long last = System.nanoTime() - PAUSE_NANOS;
    private boolean broken;

    private CompiledControl(AttoDeployEndpointV1 endpoint, Duration drain, boolean cancels, int trialReceives, Duration trialTime) {
        this.trialReceives = trialReceives;
        this.trialTime = trialTime;
        this.endpoint = endpoint;
        this.drain = drain;
        this.cancels = cancels;
    }

    static boolean isOption(String argument) {
        return argument.startsWith(SOCKET) || argument.startsWith(SERVICE) || argument.startsWith(STORE) || argument.startsWith(TRUST)
                || isOrdinaryOption(argument);
    }
    /** For ordinary actors. A worker pool has its own time, and its workers have no trial. */
    static boolean isOrdinaryOption(String argument) {
        return argument.startsWith(DRAIN) || argument.startsWith(LATE) || argument.startsWith(TRIAL_RECEIVES) || argument.startsWith(TRIAL_TIME);
    }

    /** The value of the option, or null without it. */
    private static String value(List<String> options, String name) {
        List<String> found = options.stream().filter(option -> option.startsWith(name)).toList();
        if (found.size() > 1) throw new IllegalArgumentException("a program has at most one " + name.substring(0, name.length() - 1));
        return found.isEmpty() ? null : found.getFirst().substring(name.length());
    }

    /** Before any actor runs, so that a program that was asked to listen for an operator does, or does not start. */
    static CompiledControl open(List<String> options, Class<?> program) throws IOException {
        if (options.isEmpty()) return null;
        String socket = value(options, SOCKET), service = value(options, SERVICE), store = value(options, STORE), trust = value(options, TRUST),
                time = value(options, DRAIN), late = value(options, LATE),
                trialReceives = value(options, TRIAL_RECEIVES), trialTime = value(options, TRIAL_TIME);
        if ((socket == null) == (service == null))
            throw new IllegalArgumentException("a program has one actor control socket, or the name of its service");
        if (time != null && !time.matches("[1-9][0-9]{0,8}")) throw new IllegalArgumentException("--actor-drain-ms needs a number of milliseconds");
        if (late != null && !late.equals("cancel") && !late.equals("roll-back"))
            throw new IllegalArgumentException("--actor-drain-policy is cancel or roll-back");
        for (String number : new String[] {trialReceives, trialTime})
            if (number != null && !number.matches("[0-9]{1,9}"))
                throw new IllegalArgumentException("--actor-trial-receives and --actor-trial-ms need a number, and both 0 is no trial");
        AttoDeployEndpointV1 endpoint = socket != null ? AttoDeployEndpointV1.open(Path.of(socket)) : AttoDeployEndpointV1.openService(service);
        try {
            if (trust != null) endpoint.trust(Path.of(trust));
            if (store != null) endpoint.keepPromoted(Path.of(store), build(program),
                    (int) CONFIRM.toMillis(), line -> System.err.println("actor control: " + line));
        } catch (IOException | RuntimeException failure) {
            endpoint.close();
            throw failure;
        }
        return new CompiledControl(endpoint, Duration.ofMillis(time == null ? 30_000 : Long.parseLong(time)), "cancel".equals(late),
                trialReceives == null ? 100 : Integer.parseInt(trialReceives),
                Duration.ofMillis(trialTime == null ? 60_000 : Long.parseLong(trialTime)));
    }

    void mainCode(String sha256) { endpoint.mainCode(sha256); }

    /** How long an ordinary actor may take to finish its old work. */
    Duration drain() { return drain; }
    /** Whether that work is cancelled then, unless the deploy says something else. */
    boolean cancels() { return cancels; }
    /** After so many receives and so much time without a failure, new code of an actor counts as proven. */
    void setTrial(ActorRuntime runtime) { runtime.upgradeTrial(trialReceives, trialTime); }

    /** Names and bytes of all classes next to the program's root, so a program that is compiled again without a change is the same build. */
    private static String build(Class<?> program) throws IOException {
        var source = program.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) throw new IOException("a store for promoted versions needs a program that runs from class files");
        Path files;
        try { files = Path.of(source.getLocation().toURI()); }
        catch (java.net.URISyntaxException | IllegalArgumentException unusable) { throw new IOException("cannot read the program's class files", unusable); }
        if (Files.isDirectory(files)) return digest(files);
        try (var jar = FileSystems.newFileSystem(files)) { return digest(jar.getPath("/")); }
    }

    private static String digest(Path root) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        Map<String, Path> classes = new TreeMap<>();
        try (var walk = Files.walk(root)) {
            for (Path file : walk.filter(file -> file.toString().endsWith(".class")).toList())
                classes.put(root.relativize(file).toString().replace(java.io.File.separatorChar, '/'), file);
        }
        for (var file : classes.entrySet()) {
            byte[] bytes = Files.readAllBytes(file.getValue());
            digest.update((file.getKey() + "\n" + bytes.length + "\n").getBytes(StandardCharsets.UTF_8));
            digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Returns soon. Does nothing if it was called a moment ago, so that it does not slow the program down. */
    void poll() { if (System.nanoTime() - last >= PAUSE_NANOS) poll(0); }

    /** Serves for at most this long. */
    void poll(int milliseconds) {
        try {
            if (broken) Thread.sleep(milliseconds);
            else endpoint.poll(milliseconds);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            broken = true; // the program itself goes on
            System.err.println("actor control stopped: " + failure);
        }
        last = System.nanoTime();
    }

    /**
     * Before the first actor of the target. With a store this waits for the disk, and for a stored version
     * to load: the first actor has to start on the right code.
     */
    void offer(String name, String type, AttoDeployTargetV1 target) {
        for (int at = 1; at <= AttoDeployEndpointV1.MAXIMUM_TARGETS; at++) {
            if (endpoint.add(at == 1 ? name : name + "-" + at, type, target)) return;
        }
        System.err.println("actor control cannot offer another cohort of " + type);
    }

    /** The program ended well, so its versions may start again. */
    void confirm() { endpoint.confirmStart(); }

    @Override public void close() throws IOException { endpoint.close(); }
}
