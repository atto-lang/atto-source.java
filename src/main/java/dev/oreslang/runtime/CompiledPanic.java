package dev.oreslang.runtime;

/** A {@code panic!} of a directly compiled program: no {@code try} catches it, and in an actor it runs no cleanup. */
public final class CompiledPanic extends RuntimeException implements UntrappableTaskFailure {
    public CompiledPanic(String message) { super(message, null, true, false); }
}
