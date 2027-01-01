package dev.atto.tenancy;

import java.nio.file.Path;
import java.util.Objects;

/**
 * The files that one tenant can reach. Each of the six scopes has to allow an operation, and none may deny it.
 *
 * @param root an absolute path, and no symbolic link. The tenant's paths are relative to it, and cannot leave it
 * @param host what this process allows any tenant
 * @param artifact what the guest was built for
 * @param launch what this launch asks for
 * @param delegation what the actor was lent by whoever started it
 * @param maxWrittenBytes in all, so that a tenant cannot fill the disk
 */
public record FileGrant(
        Path root, FileScopes host, FileScopes artifact, FileScopes launch, FileScopes tenant, FileScopes actor, FileScopes delegation,
        long maxWrittenBytes) {
    public FileGrant {
        Objects.requireNonNull(root);
        Objects.requireNonNull(host);
        Objects.requireNonNull(artifact);
        Objects.requireNonNull(launch);
        Objects.requireNonNull(tenant);
        Objects.requireNonNull(actor);
        Objects.requireNonNull(delegation);
        if (maxWrittenBytes < 0) throw new IllegalArgumentException("negative limit"); // the core would read a huge one
    }

    /** The same scopes six times, for who decides all of this alone. 64 MiB may be written. */
    public FileGrant(Path root, FileScopes scopes) {
        this(root, scopes, scopes, scopes, scopes, scopes, scopes, 64L << 20);
    }
}
