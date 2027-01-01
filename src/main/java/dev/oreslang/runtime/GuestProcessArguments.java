package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** Explicit host-to-context argument snapshot. Host policy arguments and the
 * JVM command line are never used as the guest argument vector. */
public final class GuestProcessArguments {
    private GuestProcessArguments() {}

    private static final int MAX_ARGUMENTS = 1024;
    private static final int MAX_ARGUMENT_BYTES = 65_536;

    private record Provision(Thread owner, List<String> arguments) {}
    private static final ThreadLocal<Provision> PENDING = new ThreadLocal<>();

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override void close();
    }

    /** The context constructed on this trusted host thread consumes the
     * immutable snapshot at most once; no carrier needs ThreadLocal access. */
    public static Scope provision(List<String> args) {
        Objects.requireNonNull(args, "guest arguments");
        if (args.size() > MAX_ARGUMENTS)
            throw new IllegalArgumentException("guest argument count exceeds 1024");
        var snapshot = List.copyOf(args);
        var utf8 = StandardCharsets.UTF_8.newEncoder();
        for (String arg : snapshot) {
            if (arg.indexOf('\0') >= 0 || arg.length() > MAX_ARGUMENT_BYTES
                    || !utf8.canEncode(arg)
                    || arg.getBytes(StandardCharsets.UTF_8).length > MAX_ARGUMENT_BYTES)
                throw new IllegalArgumentException("invalid or oversized guest argument");
        }
        if (PENDING.get() != null)
            throw new IllegalStateException("nested guest argument provisioning refused");
        var token = new Provision(Thread.currentThread(), snapshot);
        PENDING.set(token);
        return () -> {
            if (Thread.currentThread() != token.owner())
                throw new IllegalStateException("guest argument scope closed on another thread");
            if (PENDING.get() == token) PENDING.remove();
        };
    }

    static List<String> forNewContext() {
        Provision supplied = PENDING.get();
        PENDING.remove();
        return supplied == null ? List.of() : supplied.arguments();
    }
}
