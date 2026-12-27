package dev.oreslang.runtime;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import static dev.oreslang.runtime.ProxyStreamCreditLedgerV1.Direction.FORWARD;

// Test-only loopback endpoint. Public fixture inputs, no transport handshake.
public final class ProxyLoopbackPeer {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    public static void main(String[] args) throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            System.out.println(server.getLocalPort());
            for (String mode : new String[]{"complete", "lost", "partial"}) {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var s = new ProxyFramedSessionV1(socket, 1, 3);
                    byte[] exporter = new byte[32], context = new byte[32];
                    exporter[0] = 1;
                    context[0] = (byte)mode.length();
                    check(s.enableRoleAckAuth(exporter, context, ProxyFramedSessionV1.AckRole.INITIATOR));
                    var h = s.openAuthenticated(FORWARD, 1, 3, 1);
                    check(h != null);
                    check(s.trySend(h, new byte[]{1, 2, 3}) == ProxyFramedSessionV1.Send.SENT);
                    check(s.trySend(h, new byte[]{4}) == ProxyFramedSessionV1.Send.REJECTED);
                    byte[] frame = new byte[81];
                    if (mode.equals("complete")) {
                        for (int i = 0; i < 5; i++) {
                            check(s.tryReadInto(frame) == frame.length);
                            check(s.ackEnvelope(frame) == (i >= 3));
                            check(s.snapshot().logical() == (i < 3 ? 3 : 0));
                        }
                        check(s.trySend(h, new byte[]{4}) == ProxyFramedSessionV1.Send.SENT);
                        check(s.snapshot().logical() == 1);
                    } else {
                        try {
                            s.tryReadInto(frame);
                            throw new AssertionError("missing or partial ACK accepted");
                        } catch (IOException expected) {
                            check(("truncated " + (mode.equals("lost") ? "header" : "body")).equals(expected.getMessage()));
                        }
                        check(s.snapshot().poisoned() && s.snapshot().logical() == 3);
                    }
                    s.close();
                    check(s.retire(h) && !s.retire(h));
                    check(s.snapshot().physical() == 0 && s.snapshot().logical() == 0);
                    Arrays.fill(frame, (byte)0);
                }
            }
            System.out.println("PROXY_LOOPBACK_PASS");
        }
    }
}
