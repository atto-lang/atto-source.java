package dev.atto.tenancy;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Where the {@code atto-deploy} command finds this process: a service or a socket, and the other is null. Only this user can
 * connect.
 *
 * @param service a name, for {@code atto-deploy --service NAME}. Several processes can have the same one
 * @param socket a socket with this absolute path, in a directory that only this user can enter
 * @param store a directory for promoted versions, or null. Without it, the next process starts on its built-in ones
 * @param build with a store: names the build of this process, such as its commit. What was promoted in one build is not used in
 *     another
 */
public record DeployOptions(String service, Path socket, Path store, String build) {
    public static DeployOptions service(String name) {
        return new DeployOptions(Objects.requireNonNull(name), null, null, null);
    }
    public static DeployOptions socket(Path path) {
        return new DeployOptions(null, Objects.requireNonNull(path), null, null);
    }
    public DeployOptions withStore(Path directory, String build) {
        return new DeployOptions(service, socket, Objects.requireNonNull(directory), Objects.requireNonNull(build));
    }
}
