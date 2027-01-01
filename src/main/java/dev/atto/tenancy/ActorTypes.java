package dev.atto.tenancy;

import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The types of a guest's messages, from the {@code actors.json} next to its library. Turns JSON into messages and replies
 * into JSON. The core does this, so a value looks the same from every host language.
 *
 * <p>An enum is {@code "Case"} or <code>{"Case": {its fields}}</code>, an {@code Option} {@code "None"} or
 * <code>{"Some": value}</code>, and a class an object with all its fields. An {@code int} can be longer than what a
 * {@code double} holds. An {@code ActorRef} has no JSON, except <code>{"ActorRef": n}</code> in the methods that take a
 * list of actors.
 */
public final class ActorTypes implements AutoCloseable {
    private final TenantVmCore core;
    private final TenantVmCore.Handle handle;
    private final AtomicBoolean closed = new AtomicBoolean();

    ActorTypes(TenantVmCore core, String actorsJson, String sha256) {
        this.core = core;
        handle = core.typesRead(encode(actorsJson), sha256);
    }

    /**
     * A message for an actor of that kind. The value has to fit exactly one type that the actor receives.
     *
     * @throws ValueRefusedException that says what does not fit
     */
    public byte[] message(int kind, String json) {
        return core.toFrame(handle, index(kind), null, encode(json));
    }

    /**
     * The same for an actor that receives several types.
     *
     * @param type a class, an enum, or a type as in {@code actors.json}
     */
    public byte[] message(int kind, String type, String json) {
        if (type.indexOf(0) >= 0) throw new IllegalArgumentException("the type must not contain NUL");
        return core.toFrame(handle, index(kind), type, encode(json));
    }

    /** The arguments of an actor, as a JSON array. They are its first message, if it has any. */
    public byte[] arguments(int kind, String json) {
        return message(kind, "init", json);
    }

    /**
     * {@link #message(int, String)} in which <code>{"ActorRef": n}</code> stands for {@code actors.get(n)}, which must be
     * of the right kind, and in the tenant that the message goes to. This lets the receiver send to that actor, so never
     * pass JSON from someone else.
     */
    public byte[] message(int kind, String json, List<TenantActor> actors) {
        return frame(kind, null, json, actors);
    }

    /** {@link #arguments(int, String)}, with actors as in {@link #message(int, String, List)}. */
    public byte[] arguments(int kind, String json, List<TenantActor> actors) {
        return frame(kind, "init", json, actors);
    }

    private byte[] frame(int kind, String type, String json, List<TenantActor> actors) {
        try {
            return core.toFrame(handle, index(kind), type, encode(json), actors.stream().map(TenantActor::handle).toArray(TenantVmCore.Handle[]::new));
        } finally {
            Reference.reachabilityFence(actors);
        }
    }

    TenantVmCore.Handle handle() {
        return handle;
    }

    /** What an actor of that kind replied. An actor that answers nothing has empty replies, and they have no JSON. */
    public String reply(int kind, byte[] reply) {
        return new String(core.fromFrame(handle, index(kind), reply), StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) handle.release();
    }

    private static int index(int kind) {
        if (kind < 0) throw new IllegalArgumentException("kind must not be negative");
        return kind;
    }

    // String.getBytes would turn half of a character into another character without a word.
    private static byte[] encode(String json) {
        try {
            ByteBuffer made = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(json));
            byte[] bytes = new byte[made.remaining()];
            made.get(bytes);
            return bytes;
        } catch (CharacterCodingException half) {
            throw new ValueRefusedException("the JSON holds half of a character");
        }
    }
}
