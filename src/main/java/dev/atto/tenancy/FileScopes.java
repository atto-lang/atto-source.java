package dev.atto.tenancy;

/**
 * What may be read and written. Each is null for nothing, {@code "*"} for everything beneath the root, or a folder or file
 * beneath it, as in {@code "data/in"}. Deny wins over allow, and ignores case. On macOS a deny has to be ASCII, and while
 * one applies, every path that is not ASCII is refused.
 */
public record FileScopes(String allowRead, String allowWrite, String denyRead, String denyWrite) {
    public static final FileScopes NOTHING = new FileScopes(null, null, null, null);

    public static FileScopes allow(String read, String write) {
        return new FileScopes(read, write, null, null);
    }

    public FileScopes withDenyRead(String scope) {
        return new FileScopes(allowRead, allowWrite, scope, denyWrite);
    }
    public FileScopes withDenyWrite(String scope) {
        return new FileScopes(allowRead, allowWrite, denyRead, scope);
    }
}
