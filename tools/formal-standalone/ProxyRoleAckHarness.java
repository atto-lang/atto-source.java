package dev.oreslang.runtime;
import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import static dev.oreslang.runtime.ProxyStreamCreditLedgerV1.Direction.FORWARD;
import static dev.oreslang.runtime.ProxyFramedSessionV1.AckRole.*;
public final class ProxyRoleAckHarness {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        for (int i=0;i<100;i++) for (var local : ProxyFramedSessionV1.AckRole.values()) for (int c=2;c<=3;c++) {
            byte[] e=ProxyAckAuthHarness.key(1), context=ProxyAckAuthHarness.key(c);
            var keys=ProxySessionKeysV1.derive(e,context);
            try (var server=new ServerSocket(0,1,InetAddress.getLoopbackAddress());
                 var socket=new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort()); var peer=server.accept()) {
                peer.setSoTimeout(3000);
                var s=new ProxyFramedSessionV1(socket,1,8);
                check(!s.enableRoleAckAuth(e,context,null)&&!s.enableRoleAckAuth(new byte[32],context,local));
                check(s.enableRoleAckAuth(e,context,local)&&!s.enableRoleAckAuth(e,context,local));
                var h=s.openAuthenticated(FORWARD,1,8,1);check(h!=null);
                check(s.trySend(h,new byte[]{1,2,3})==ProxyFramedSessionV1.Send.SENT);
                var in=new DataInputStream(peer.getInputStream());check(in.readInt()==3&&in.readNBytes(3).length==3);
                byte[] own=local==INITIATOR?keys.initiatorAck():keys.responderAck();
                byte[] pk=local==INITIATOR?keys.responderAck():keys.initiatorAck();
                context[0]^=1;var old=ProxySessionKeysV1.derive(e,context);
                byte[] op=local==INITIATOR?old.responderAck():old.initiatorAck();
                check(!s.ackEnvelope(ProxyAckAuthHarness.env(keys.session(),own,0,1,1,3)));
                check(!s.ackEnvelope(ProxyAckAuthHarness.env(old.session(),op,0,1,1,3)));
                check(!s.ackEnvelope(ProxyAckAuthHarness.env(keys.session(),op,0,1,1,3))&&!s.ack(h,3));
                check(s.snapshot().logical()==3&&s.snapshot().physical()==0);
                byte[] good=ProxyAckAuthHarness.env(keys.session(),pk,0,1,1,3);
                check(s.ackEnvelope(good)&&s.ackEnvelope(good));s.close();check(!s.ackEnvelope(good)&&s.retire(h));
            }
        }
        System.out.println("400 role-bound ACK TCP scenarios PASS");
    }
}
