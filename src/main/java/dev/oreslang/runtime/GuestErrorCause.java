package dev.oreslang.runtime;

/**
 * Runtime-only marker of an error that the program threw, raised or gave to
 * {@code panic!}. Its message is the program's own text, so whoever awaits the
 * failed actor may read it. The message of any other exception stays with the host.
 */
public interface GuestErrorCause { }
