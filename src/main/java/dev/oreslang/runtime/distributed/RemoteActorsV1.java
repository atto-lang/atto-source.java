package dev.oreslang.runtime.distributed;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.function.Function;
import java.util.zip.CRC32C;

/**
 * Distributed actors v1: typed remote references with explicit
 * network-failure semantics.
 *
 * <p>Design rules:
 * <ul>
 *   <li><b>Location is visible in the type.</b> A {@link RemoteRef} is not
 *       an ActorRef: sends return a {@link SendOutcome} the caller must
 *       handle. There is no transparent remoting that turns a partition into
 *       a hang.</li>
 *   <li><b>Uncertainty is explicit.</b> {@code TimedOut} means the outcome is
 *       unknown (the message may have been processed). Only
 *       {@code Rejected}, {@code Unreachable}, {@code StaleIncarnation} and
 *       {@code ProtocolMismatch} mean "definitely not processed".</li>
 *   <li><b>Retries are safe.</b> Every frame carries (sender node, sender
 *       epoch, sequence), and receivers de-duplicate within a bounded window,
 *       so resending after a timeout is processed at most once.</li>
 *   <li><b>Incarnations are fenced.</b> A ref names an actor incarnation. After
 *       a restart, old refs get {@code StaleIncarnation} rather than talking
 *       to a different actor that happens to share the path.</li>
 *   <li><b>Protocols are pinned.</b> A ref carries the message-protocol
 *       fingerprint it was typed against, and a mismatch is rejected before
 *       decoding.</li>
 *   <li><b>Frames fail closed.</b> Versioned and bounded, with a CRC32C
 *       checksum; malformed frames are dropped and counted.</li>
 * </ul>
 */
public final class RemoteActorsV1 {
    private RemoteActorsV1() { }

    public record RemoteRef<M>(String node, String path, long incarnation, long protocol, Class<M> messageType) {
        public RemoteRef {
            requireName(node, "node");
            requireName(path, "path");
            if (incarnation <= 0) throw new IllegalArgumentException("incarnation must be positive");
            Objects.requireNonNull(messageType);
        }
    }

    public sealed interface SendOutcome {
        record Delivered(long sequence) implements SendOutcome { }
        record Rejected(String reason) implements SendOutcome { }
        record Unreachable(String node) implements SendOutcome { }
        /** The message may or may not have been processed. Retry with the same sequence. */
        record TimedOut(long sequence) implements SendOutcome { }
        record StaleIncarnation(long current) implements SendOutcome { }
        record ProtocolMismatch(long expected, long actual) implements SendOutcome { }
    }

    static void requireName(String s, String what) {
        if (s == null || s.isEmpty() || s.length() > 128 || !s.matches("[A-Za-z0-9_.:/-]+")) {
            throw new IllegalArgumentException("invalid " + what);
        }
    }

    // ---------------- wire frame ----------------
    static final int MAGIC = 0x41544452; // "ATDR"
    static final byte VERSION = 1;
    static final byte KIND_DATA = 1, KIND_ACK = 2, KIND_NACK = 3;
    public static final int MAX_PAYLOAD = 64 * 1024;
    static final int MAX_FRAME = MAX_PAYLOAD + 512;

    public record Frame(byte kind, String fromNode, long fromEpoch, long sequence, String toPath,
                        long incarnation, long protocol, int code, byte[] payload) { }

    public static byte[] encode(Frame f) {
        byte[] from = f.fromNode().getBytes(StandardCharsets.US_ASCII);
        byte[] to = f.toPath().getBytes(StandardCharsets.US_ASCII);
        if (f.payload().length > MAX_PAYLOAD) throw new IllegalArgumentException("payload exceeds " + MAX_PAYLOAD);
        ByteBuffer b = ByteBuffer.allocate(4 + 1 + 1 + 2 + from.length + 8 + 8 + 2 + to.length + 8 + 8 + 4 + 4 + f.payload().length + 4);
        b.putInt(MAGIC).put(VERSION).put(f.kind())
                .putShort((short) from.length).put(from).putLong(f.fromEpoch()).putLong(f.sequence())
                .putShort((short) to.length).put(to).putLong(f.incarnation()).putLong(f.protocol())
                .putInt(f.code()).putInt(f.payload().length).put(f.payload());
        CRC32C crc = new CRC32C();
        crc.update(b.array(), 0, b.position());
        b.putInt((int) crc.getValue());
        return b.array();
    }

    /** Decode or throw IllegalArgumentException: never a partially trusted frame. */
    public static Frame decode(byte[] bytes) {
        if (bytes == null || bytes.length < 26 || bytes.length > MAX_FRAME) throw new IllegalArgumentException("frame size");
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, bytes.length - 4);
        ByteBuffer b = ByteBuffer.wrap(bytes);
        if (b.getInt(bytes.length - 4) != (int) crc.getValue()) throw new IllegalArgumentException("checksum");
        if (b.getInt() != MAGIC || b.get() != VERSION) throw new IllegalArgumentException("magic/version");
        byte kind = b.get();
        if (kind < KIND_DATA || kind > KIND_NACK) throw new IllegalArgumentException("kind");
        String from = ascii(b, b.getShort());
        long epoch = b.getLong();
        long seq = b.getLong();
        String to = ascii(b, b.getShort());
        long inc = b.getLong();
        long proto = b.getLong();
        int code = b.getInt();
        int len = b.getInt();
        if (len < 0 || len > MAX_PAYLOAD || len != b.remaining() - 4) throw new IllegalArgumentException("payload length");
        byte[] payload = new byte[len];
        b.get(payload);
        return new Frame(kind, from, epoch, seq, to, inc, proto, code, payload);
    }

    private static String ascii(ByteBuffer b, short len) {
        if (len <= 0 || len > 128 || len > b.remaining()) throw new IllegalArgumentException("name length");
        byte[] raw = new byte[len];
        b.get(raw);
        String s = new String(raw, StandardCharsets.US_ASCII);
        requireName(s, "frame name");
        return s;
    }

    // ---------------- receiver-side de-duplication ----------------
    /** Sliding window per (sender node, epoch): at-most-once processing of retries. */
    static final class Dedup {
        static final int WINDOW = 1024;
        private final Map<String, long[]> highest = new HashMap<>();
        private final Map<String, java.util.BitSet> seen = new HashMap<>();

        /** True if this is the first time (key, seq) is processed; false for duplicates or too-old frames. */
        boolean firstTime(String sender, long epoch, long seq) {
            String key = sender + "#" + epoch;
            long[] hi = highest.computeIfAbsent(key, k -> new long[]{0});
            java.util.BitSet bits = seen.computeIfAbsent(key, k -> new java.util.BitSet(WINDOW));
            if (seq <= 0 || seq <= hi[0] - WINDOW) return false;
            if (seq > hi[0]) {
                for (long s = Math.max(hi[0] + 1, seq - WINDOW + 1); s <= seq; s++) bits.clear((int) (s % WINDOW));
                if (seq - hi[0] >= WINDOW) bits.clear();
                hi[0] = seq;
            }
            int slot = (int) (seq % WINDOW);
            if (bits.get(slot)) return false;
            bits.set(slot);
            return true;
        }
    }

    // ---------------- deterministic simulated network ----------------
    /** Seeded network with drop, duplication and partitions, for deterministic tests. */
    public static final class SimNetwork {
        private final Random random;
        private final Map<String, Node> nodes = new HashMap<>();
        private final java.util.Set<String> partitioned = new java.util.HashSet<>();
        private double dropRate;
        private double duplicateRate;
        private long corrupted;

        public SimNetwork(long seed) { random = new Random(seed); }

        public void setDropRate(double r) { dropRate = r; }
        public void setDuplicateRate(double r) { duplicateRate = r; }
        public void partition(String a, String b) { partitioned.add(edge(a, b)); }
        public void heal(String a, String b) { partitioned.remove(edge(a, b)); }
        public long corruptedFrames() { return corrupted; }
        private static String edge(String a, String b) { return a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a; }

        public Node node(String name, long epoch) {
            requireName(name, "node");
            Node n = new Node(this, name, epoch);
            if (nodes.putIfAbsent(name, n) != null) throw new IllegalStateException("duplicate node " + name);
            return n;
        }

        /** Deliver bytes; returns reply bytes (possibly null if lost). */
        byte[] transmit(String from, String to, byte[] frame) {
            Node target = nodes.get(to);
            if (target == null || partitioned.contains(edge(from, to))) return null;
            if (random.nextDouble() < dropRate) return null; // request lost
            byte[] reply = target.handle(frame);
            if (random.nextDouble() < duplicateRate) target.handle(frame); // network duplicate
            if (random.nextDouble() < dropRate) return null; // reply lost: sender cannot know
            return reply;
        }

        void countCorrupt() { corrupted++; }
        boolean knows(String node) { return nodes.containsKey(node); }
    }

    public static final class Node {
        private final SimNetwork net;
        private final String name;
        private final long epoch;
        private long nextSeq = 1;
        private final Dedup dedup = new Dedup();
        private final Map<String, Hosted<?>> actors = new HashMap<>();

        private record Hosted<M>(long incarnation, long protocol, Function<byte[], M> decoder, List<M> mailbox) { }

        Node(SimNetwork net, String name, long epoch) {
            this.net = net;
            this.name = name;
            this.epoch = epoch;
        }

        /** Host an actor incarnation; returns a typed ref others can send to. */
        public <M> RemoteRef<M> host(String path, long incarnation, long protocol, Class<M> type, Function<byte[], M> decoder) {
            actors.put(path, new Hosted<>(incarnation, protocol, decoder, new ArrayList<>()));
            return new RemoteRef<>(name, path, incarnation, protocol, type);
        }

        @SuppressWarnings("unchecked")
        public <M> List<M> mailbox(String path) {
            return List.copyOf((List<M>) actors.get(path).mailbox());
        }

        public long allocateSequence() { return nextSeq++; }

        /** Send once with a fresh sequence. */
        public <M> SendOutcome send(RemoteRef<M> ref, byte[] payload) {
            return sendWithSequence(ref, payload, allocateSequence());
        }

        /** Resend with a caller-held sequence (safe retry after TimedOut). */
        public <M> SendOutcome sendWithSequence(RemoteRef<M> ref, byte[] payload, long seq) {
            if (!net.knows(ref.node())) return new SendOutcome.Unreachable(ref.node());
            byte[] frame = encode(new Frame(KIND_DATA, name, epoch, seq, ref.path(), ref.incarnation(), ref.protocol(), 0, payload));
            byte[] reply = net.transmit(name, ref.node(), frame);
            if (reply == null) return new SendOutcome.TimedOut(seq);
            Frame r;
            try {
                r = decode(reply);
            } catch (IllegalArgumentException e) {
                net.countCorrupt();
                return new SendOutcome.TimedOut(seq);
            }
            if (r.kind() == KIND_ACK) return new SendOutcome.Delivered(seq);
            return switch (r.code()) {
                case 1 -> new SendOutcome.StaleIncarnation(r.incarnation());
                case 2 -> new SendOutcome.ProtocolMismatch(r.protocol(), ref.protocol());
                default -> new SendOutcome.Rejected(new String(r.payload(), StandardCharsets.UTF_8));
            };
        }

        byte[] handle(byte[] bytes) {
            Frame f;
            try {
                f = decode(bytes);
            } catch (IllegalArgumentException e) {
                net.countCorrupt();
                return null;
            }
            Hosted<?> h = actors.get(f.toPath());
            if (h == null) return nack(f, 3, 0, 0, "no such actor");
            if (h.incarnation() != f.incarnation()) return nack(f, 1, h.incarnation(), 0, "stale incarnation");
            if (h.protocol() != f.protocol()) return nack(f, 2, 0, h.protocol(), "protocol mismatch");
            if (dedup.firstTime(f.fromNode(), f.fromEpoch(), f.sequence())) {
                deliver(h, f.payload());
            }
            return encode(new Frame(KIND_ACK, name, epoch, f.sequence(), f.toPath(), h.incarnation(), h.protocol(), 0, new byte[0]));
        }

        private static <M> void deliver(Hosted<M> h, byte[] payload) {
            h.mailbox().add(h.decoder().apply(payload));
        }

        private byte[] nack(Frame f, int code, long incarnation, long protocol, String reason) {
            return encode(new Frame(KIND_NACK, name, epoch, f.sequence(), f.toPath(), incarnation, protocol, code,
                    reason.getBytes(StandardCharsets.UTF_8)));
        }
    }

    /** Bounded retry policy: retries TimedOut with the SAME sequence (idempotent). */
    public static SendOutcome sendWithRetry(Node node, RemoteRef<?> ref, byte[] payload, int maxAttempts) {
        if (maxAttempts < 1 || maxAttempts > 32) throw new IllegalArgumentException("maxAttempts must be in [1, 32]");
        long seq = node.allocateSequence();
        SendOutcome last = null;
        for (int i = 0; i < maxAttempts; i++) {
            last = node.sendWithSequence(ref, payload, seq);
            if (!(last instanceof SendOutcome.TimedOut)) return last;
        }
        return last;
    }
}
