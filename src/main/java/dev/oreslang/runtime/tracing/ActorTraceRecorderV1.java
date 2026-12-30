package dev.oreslang.runtime.tracing;

import dev.oreslang.runtime.TraceContextV1;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * End-to-end actor lifecycle and message tracing with correlated structured
 * logs (v1).
 *
 * <p>Every actor incarnation and every message gets a W3C span
 * ({@link TraceContextV1}) linked to its cause:
 * <ul>
 *   <li>SPAWN: a child span of the spawner's current span (or a new trace
 *       for root actors);</li>
 *   <li>SEND: a child span of the sender's current span; the returned
 *       context travels in the envelope (no heap references cross actors);</li>
 *   <li>RECEIVE: a child span of the SEND span, so one trace follows a request
 *       through any number of actor hops;</li>
 *   <li>STOP / CRASH / RESTART: terminal or recovery events on the
 *       incarnation's span; a restart opens a new incarnation span that is
 *       linked to the crashed one.</li>
 * </ul>
 *
 * <p>Structured LOG records carry the actor, incarnation, trace and span IDs
 * automatically. Fields are bounded (16 per record, 256-char strings with a
 * truncation flag), keys are validated, and secret-looking keys are redacted
 * before the record is stored. This is key-based redaction, not detection of arbitrary sensitive values.
 *
 * <p>The recorder uses a bounded ring and bounded inventories; synchronized methods may contend. It
 * counts dropped events. Span IDs come from a SplitMix64 stream; tests pass
 * a seed for reproducible traces, and production seeds from SecureRandom.
 * It does no I/O: export is a separate, explicit drain.
 */
public final class ActorTraceRecorderV1 {
    public enum Kind { SPAWN, SEND, RECEIVE, LOG, STOP, CRASH, RESTART }

    public record Event(
            long seq, Kind kind, String actor, int incarnation, String peer, long messageId,
            TraceContextV1 context, long parentSpanId, Map<String, Object> fields) {
    }

    public static final int MAX_FIELDS = 16;
    public static final int MAX_STRING = 256;
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_.]{0,63}");
    private static final Pattern ACTOR = Pattern.compile("[A-Za-z0-9_.:/-]{1,128}");
    private static final Set<String> SECRET_WORDS =
            Set.of("password", "passwd", "secret", "token", "authorization", "cookie", "api_key", "apikey");

    private final Event[] ring;
    private long nextSeq;
    private long dropped;
    private long rng;
    private long nextMessageId = 1;
    private final Map<String, TraceContextV1> current = new HashMap<>();
    private final Map<String, Integer> incarnations = new HashMap<>();
    private record Pending(String actor, int incarnation, TraceContextV1 context) {}
    private final Map<Long, Pending> inFlight = new HashMap<>();
    private final Map<String, TraceContextV1> crashedContexts = new HashMap<>();
    private static final Set<String> RESERVED = Set.of("seq", "kind", "actor", "incarnation", "traceparent", "parent_span", "peer", "message_id", "level");

    public ActorTraceRecorderV1(int capacity, long seed) {
        if (capacity < 1 || capacity > 1 << 20) throw new IllegalArgumentException("capacity must be in [1, 2^20]");
        this.ring = new Event[capacity];
        this.rng = seed;
    }

    public static ActorTraceRecorderV1 withSecureSeed(int capacity) {
        return new ActorTraceRecorderV1(capacity, new SecureRandom().nextLong());
    }

    private long nextId() {
        long z;
        do {
            z = (rng += 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            z = z ^ (z >>> 31);
        } while (z == 0);
        return z;
    }

    private TraceContextV1 child(TraceContextV1 parent) {
        return new TraceContextV1(parent.traceHigh(), parent.traceLow(), nextId(), parent.flags());
    }

    private static String checkActor(String actor) {
        if (actor == null || !ACTOR.matcher(actor).matches()) {
            throw new IllegalArgumentException("invalid actor id");
        }
        return actor;
    }

    private TraceContextV1 requireLive(String actor) {
        TraceContextV1 ctx = current.get(checkActor(actor));
        if (ctx == null) throw new IllegalStateException("actor " + actor + " is not live in this trace recorder");
        return ctx;
    }

    private synchronized void append(Kind kind, String actor, String peer, long messageId,
                                     TraceContextV1 ctx, long parentSpan, Map<String, Object> fields) {
        long seq = nextSeq++;
        int slot = (int) (seq % ring.length);
        if (ring[slot] != null) dropped++;
        ring[slot] = new Event(seq, kind, actor, incarnations.getOrDefault(actor, 0), peer, messageId,
                ctx, parentSpan, fields);
    }

    /** Spawn a root actor (new trace) or a child of {@code parent}'s current span. */
    public synchronized TraceContextV1 spawn(String actor, String parent, boolean sampled) {
        checkActor(actor);
        if (current.containsKey(actor)) throw new IllegalStateException("actor " + actor + " is already live");
        if (!incarnations.containsKey(actor) && incarnations.size() >= ring.length)
            throw new IllegalStateException("trace actor inventory is full");
        TraceContextV1 ctx;
        long parentSpan = 0;
        if (parent == null) {
            ctx = new TraceContextV1(nextId(), nextId(), nextId(), sampled ? 1 : 0);
        } else {
            TraceContextV1 p = requireLive(parent);
            ctx = child(p);
            parentSpan = p.spanId();
        }
        incarnations.merge(actor, 1, Math::addExact);
        crashedContexts.remove(actor);
        current.put(actor, ctx);
        append(Kind.SPAWN, actor, parent, 0, ctx, parentSpan, Map.of());
        return ctx;
    }

    /** Record a send; returns the message id that the envelope must carry. */
    public synchronized long send(String from, String to, String messageType) {
        TraceContextV1 sender = requireLive(from);
        requireLive(to);
        if (inFlight.size() >= ring.length) throw new IllegalStateException("trace pending inventory is full");
        Map<String, Object> f = fields(Map.of("message.type", messageType));
        long id = nextMessageId;
        nextMessageId = Math.addExact(nextMessageId, 1);
        TraceContextV1 ctx = child(sender);
        inFlight.put(id, new Pending(to, incarnations.get(to), ctx));
        append(Kind.SEND, from, to, id, ctx, sender.spanId(), f);
        return id;
    }

    /** Record that {@code actor} began handling message {@code messageId}. */
    public synchronized TraceContextV1 receive(String actor, long messageId) {
        requireLive(actor);
        Pending pending = inFlight.get(messageId);
        if (pending == null || !pending.actor().equals(actor) || pending.incarnation() != incarnations.get(actor))
            throw new IllegalStateException("message not pending for this actor incarnation");
        inFlight.remove(messageId);
        TraceContextV1 sendCtx = pending.context();
        TraceContextV1 ctx = child(sendCtx);
        current.put(actor, ctx);
        append(Kind.RECEIVE, actor, null, messageId, ctx, sendCtx.spanId(), Map.of());
        return ctx;
    }

    /** Structured log correlated with the actor's current span. */
    public synchronized void log(String actor, String level, Map<String, ?> fields) {
        TraceContextV1 ctx = requireLive(actor);
        Map<String, Object> f = new LinkedHashMap<>();
        if (level == null || !level.matches("[A-Za-z]{1,16}")) throw new IllegalArgumentException("invalid log level");
        f.put("level", level.toUpperCase(Locale.ROOT));
        f.putAll(fields(fields));
        append(Kind.LOG, actor, null, 0, ctx, 0, Collections.unmodifiableMap(f));
    }

    public synchronized void stop(String actor, String reason) {
        TraceContextV1 ctx = requireLive(actor);
        Map<String, Object> f = fields(Map.of("reason", reason));
        current.remove(actor);
        inFlight.values().removeIf(p -> p.actor().equals(actor));
        crashedContexts.remove(actor);
        append(Kind.STOP, actor, null, 0, ctx, 0, f);
    }

    public synchronized void crash(String actor, String errorType) {
        TraceContextV1 ctx = requireLive(actor);
        Map<String, Object> f = fields(Map.of("error.type", errorType));
        current.remove(actor);
        inFlight.values().removeIf(p -> p.actor().equals(actor));
        crashedContexts.put(actor, ctx);
        append(Kind.CRASH, actor, null, 0, ctx, 0, f);
    }

    /** Restart after a crash: a new incarnation span, linked to the crash span. */
    public synchronized TraceContextV1 restart(String actor, TraceContextV1 crashed) {
        checkActor(actor);
        if (current.containsKey(actor)) throw new IllegalStateException("actor " + actor + " is still live");
        if (!incarnations.containsKey(actor)) throw new IllegalStateException("actor " + actor + " never ran");
        if (!Objects.equals(crashedContexts.get(actor), Objects.requireNonNull(crashed)))
            throw new IllegalStateException("restart requires the exact recorded crash context");
        TraceContextV1 ctx = child(crashed);
        incarnations.merge(actor, 1, Math::addExact);
        crashedContexts.remove(actor);
        current.put(actor, ctx);
        append(Kind.RESTART, actor, null, 0, ctx, crashed.spanId(), Map.of());
        return ctx;
    }

    static Map<String, Object> fields(Map<String, ?> in) {
        if (in.size() > MAX_FIELDS) throw new IllegalArgumentException("more than " + MAX_FIELDS + " fields");
        Map<String, Object> out = new LinkedHashMap<>();
        in.keySet().stream().sorted().forEach(key -> {
            if (!KEY.matcher(key).matches() || RESERVED.contains(key) || key.endsWith(".truncated"))
                throw new IllegalArgumentException("invalid or reserved field key '" + key + "'");
            Object v = in.get(key);
            if (isSecret(key)) {
                out.put(key, "[REDACTED]");
            } else if (v instanceof Long || v instanceof Integer || v instanceof Boolean) {
                out.put(key, v instanceof Integer i ? (long) i : v);
            } else if (v instanceof String s) {
                if (s.length() > MAX_STRING) {
                    out.put(key, s.substring(0, MAX_STRING));
                    out.put(key + ".truncated", true);
                } else {
                    out.put(key, s);
                }
            } else {
                throw new IllegalArgumentException("field '" + key + "' must be long, int, boolean or String");
            }
        });
        return Collections.unmodifiableMap(out);
    }

    private static boolean isSecret(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        for (String w : SECRET_WORDS) if (k.contains(w)) return true;
        return false;
    }

    public synchronized long droppedCount() {
        return dropped;
    }

    /** Retained events, oldest first. */
    public synchronized List<Event> snapshot() {
        List<Event> out = new ArrayList<>(ring.length);
        long first = Math.max(0, nextSeq - ring.length);
        for (long s = first; s < nextSeq; s++) out.add(ring[(int) (s % ring.length)]);
        return out;
    }

    /** Walk parent links from a span back to the root: answers "why did this happen". */
    public synchronized List<Event> causalChain(long spanId) {
        Map<Long, Event> bySpan = new HashMap<>();
        for (Event e : snapshot()) if (e.kind() != Kind.LOG) bySpan.putIfAbsent(e.context().spanId(), e);
        List<Event> chain = new ArrayList<>();
        Event e = bySpan.get(spanId);
        while (e != null && chain.size() < ring.length) {
            chain.add(e);
            e = e.parentSpanId() == 0 ? null : bySpan.get(e.parentSpanId());
        }
        Collections.reverse(chain);
        return chain;
    }

    /** One JSON object per line, fixed key order, RFC 8259 escaping. */
    public static String toJsonLine(Event e) {
        StringBuilder b = new StringBuilder(160);
        b.append("{\"seq\":").append(e.seq())
                .append(",\"kind\":\"").append(e.kind()).append('"')
                .append(",\"actor\":").append(json(e.actor()))
                .append(",\"incarnation\":").append(e.incarnation())
                .append(",\"traceparent\":\"").append(e.context().traceparent()).append('"');
        if (e.parentSpanId() != 0) b.append(",\"parent_span\":\"").append(String.format("%016x", e.parentSpanId())).append('"');
        if (e.peer() != null) b.append(",\"peer\":").append(json(e.peer()));
        if (e.messageId() != 0) b.append(",\"message_id\":").append(e.messageId());
        for (var f : e.fields().entrySet()) {
            b.append(',').append(json(f.getKey())).append(':');
            Object v = f.getValue();
            b.append(v instanceof String s ? json(s) : String.valueOf(v));
        }
        return b.append('}').toString();
    }

    static String json(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }
}
