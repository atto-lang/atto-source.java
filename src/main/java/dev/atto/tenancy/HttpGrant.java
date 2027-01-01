package dev.atto.tenancy;

import java.time.Duration;
import java.util.Objects;

/**
 * The web servers that one tenant can call. Each of the six scopes has to allow a call, and none may deny it. They are those
 * of {@link FileGrant}.
 *
 * @param maxOpen calls at once. One more fails
 * @param timeout for a whole call
 * @param maxBodyBytes of an answer. Never more than 1 MiB
 */
public record HttpGrant(
        HttpScopes host, HttpScopes artifact, HttpScopes launch, HttpScopes tenant, HttpScopes actor, HttpScopes delegation,
        int maxOpen, Duration timeout, long maxBodyBytes) {
    public HttpGrant {
        Objects.requireNonNull(host);
        Objects.requireNonNull(artifact);
        Objects.requireNonNull(launch);
        Objects.requireNonNull(tenant);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(delegation);
        Objects.requireNonNull(timeout);
    }

    /** The same scopes six times, for who decides all of this alone. 4 calls at once, 10 seconds and 1 MiB for each. */
    public HttpGrant(HttpScopes scopes) {
        this(scopes, scopes, scopes, scopes, scopes, scopes, 4, Duration.ofSeconds(10), 1 << 20);
    }

    int timeoutMs() {
        // Not Duration.toMillis, which throws for a very long one.
        if (timeout.isNegative()) return 0;
        return timeout.getSeconds() >= Integer.MAX_VALUE / 1000 ? Integer.MAX_VALUE : (int) timeout.toMillis();
    }
}
