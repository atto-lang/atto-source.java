package dev.oreslang.runtime.distributed;

import dev.oreslang.runtime.distributed.RemoteActorsV1.Frame;
import dev.oreslang.runtime.distributed.RemoteActorsV1.Node;
import dev.oreslang.runtime.distributed.RemoteActorsV1.RemoteRef;
import dev.oreslang.runtime.distributed.RemoteActorsV1.SendOutcome;
import dev.oreslang.runtime.distributed.RemoteActorsV1.SimNetwork;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RemoteActorsV1Test {
    private static final long PROTO = 0xC0FFEEL;
    private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static String s(byte[] x) { return new String(x, StandardCharsets.UTF_8); }

    @Test
    void typedSendIsDeliveredAndAcknowledged() {
        SimNetwork net = new SimNetwork(1);
        Node a = net.node("a", 1);
        Node bNode = net.node("b", 1);
        RemoteRef<String> counter = bNode.host("counter", 1, PROTO, String.class, RemoteActorsV1Test::s);
        assertInstanceOf(SendOutcome.Delivered.class, a.send(counter, b("inc")));
        assertEquals(List.of("inc"), bNode.mailbox("counter"));
    }

    @Test
    void partitionsAreVisibleNotHangs() {
        SimNetwork net = new SimNetwork(2);
        Node a = net.node("a", 1);
        Node bNode = net.node("b", 1);
        RemoteRef<String> ref = bNode.host("x", 1, PROTO, String.class, RemoteActorsV1Test::s);
        net.partition("a", "b");
        assertInstanceOf(SendOutcome.TimedOut.class, a.send(ref, b("lost")));
        assertTrue(bNode.mailbox("x").isEmpty());
        net.heal("a", "b");
        assertInstanceOf(SendOutcome.Delivered.class, a.send(ref, b("ok")));
        RemoteRef<String> ghost = new RemoteRef<>("nowhere", "x", 1, PROTO, String.class);
        assertInstanceOf(SendOutcome.Unreachable.class, a.send(ghost, b("?")));
    }

    @Test
    void retriesAfterLostRepliesAreProcessedExactlyOnce() {
        SimNetwork net = new SimNetwork(3);
        net.setDropRate(0.4);
        net.setDuplicateRate(0.3);
        Node a = net.node("a", 1);
        Node bNode = net.node("b", 1);
        RemoteRef<String> ref = bNode.host("ledger", 1, PROTO, String.class, RemoteActorsV1Test::s);
        int delivered = 0, unknown = 0;
        for (int i = 0; i < 200; i++) {
            SendOutcome o = RemoteActorsV1.sendWithRetry(a, ref, b("tx" + i), 16);
            if (o instanceof SendOutcome.Delivered) delivered++; else unknown++;
        }
        List<String> box = bNode.mailbox("ledger");
        assertEquals(box.size(), new HashSet<>(box).size(), "no message processed twice despite retries and duplicates");
        assertTrue(box.size() >= delivered, "every acknowledged send was processed");
        assertEquals(200, delivered + unknown);
        assertTrue(delivered > 150, "retries recover most sends: " + delivered);
    }

    @Test
    void restartedActorFencesOldRefs() {
        SimNetwork net = new SimNetwork(4);
        Node a = net.node("a", 1);
        Node bNode = net.node("b", 1);
        RemoteRef<String> old = bNode.host("svc", 1, PROTO, String.class, RemoteActorsV1Test::s);
        RemoteRef<String> fresh = bNode.host("svc", 2, PROTO, String.class, RemoteActorsV1Test::s);
        SendOutcome o = a.send(old, b("to old"));
        assertEquals(new SendOutcome.StaleIncarnation(2), o);
        assertInstanceOf(SendOutcome.Delivered.class, a.send(fresh, b("to new")));
        assertEquals(List.of("to new"), bNode.mailbox("svc"));
    }

    @Test
    void protocolMismatchIsRejectedBeforeDecoding() {
        SimNetwork net = new SimNetwork(5);
        Node a = net.node("a", 1);
        Node bNode = net.node("b", 1);
        bNode.host("svc", 1, PROTO, String.class, x -> { throw new AssertionError("decoder must not run"); });
        RemoteRef<String> wrong = new RemoteRef<>("b", "svc", 1, 0xBADL, String.class);
        assertEquals(new SendOutcome.ProtocolMismatch(PROTO, 0xBADL), a.send(wrong, b("x")));
        RemoteRef<String> missing = new RemoteRef<>("b", "nope", 1, PROTO, String.class);
        assertInstanceOf(SendOutcome.Rejected.class, a.send(missing, b("x")));
    }

    @Test
    void framesRoundTripAndCorruptionFailsClosed() {
        Frame f = new Frame((byte) 1, "node-a", 7, 42, "orders/7", 3, PROTO, 0, b("payload"));
        byte[] wire = RemoteActorsV1.encode(f);
        Frame back = RemoteActorsV1.decode(wire);
        assertEquals(f.sequence(), back.sequence());
        assertEquals(f.toPath(), back.toPath());
        assertArrayEquals(f.payload(), back.payload());
        for (int i = 0; i < wire.length; i++) {
            byte[] bad = wire.clone();
            bad[i] ^= 0x10;
            int at = i;
            assertThrows(IllegalArgumentException.class, () -> RemoteActorsV1.decode(bad), "bit flip at " + at);
        }
        assertThrows(IllegalArgumentException.class, () -> RemoteActorsV1.decode(new byte[10]));
        assertThrows(IllegalArgumentException.class,
                () -> RemoteActorsV1.encode(new Frame((byte) 1, "a", 1, 1, "p", 1, 1, 0, new byte[RemoteActorsV1.MAX_PAYLOAD + 1])));
    }

    @Test
    void dedupWindowRejectsReplaysAndAncientFrames() {
        var d = new RemoteActorsV1.Dedup();
        assertTrue(d.firstTime("a", 1, 5));
        assertTrue(!d.firstTime("a", 1, 5));
        assertTrue(d.firstTime("a", 1, 3), "out-of-order within window is fine");
        assertTrue(d.firstTime("a", 2, 5), "new sender epoch is a new stream");
        assertTrue(d.firstTime("a", 1, 5000));
        assertTrue(!d.firstTime("a", 1, 10), "older than the window is refused");
        assertTrue(!d.firstTime("a", 1, 0));
    }
}
