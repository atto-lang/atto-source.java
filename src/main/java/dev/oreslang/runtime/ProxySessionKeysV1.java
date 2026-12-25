package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Host-only derivation from an authenticated fresh exporter and context hash. */
final class ProxySessionKeysV1 {
    private final byte[] session, initiator, responder;
    private ProxySessionKeysV1(byte[] s, byte[] i, byte[] r) { session=s; initiator=i; responder=r; }
    byte[] session() { return session.clone(); }
    byte[] initiatorAck() { return initiator.clone(); }
    byte[] responderAck() { return responder.clone(); }
    private static boolean zero(byte[] b) { int x=0; for(byte v:b)x|=v;return x==0; }
    private static byte[] mac(byte[] key, byte[] msg) throws GeneralSecurityException {
        var m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));return m.doFinal(msg);
    }
    private static byte[] expand(byte[] prk,String label) throws GeneralSecurityException {
        byte[] info=label.getBytes(StandardCharsets.US_ASCII);
        byte[] block=Arrays.copyOf(info,info.length+1);block[info.length]=1;return mac(prk,block);
    }
    static ProxySessionKeysV1 derive(byte[] exporter,byte[] transcript) throws GeneralSecurityException {
        if(exporter==null||transcript==null||exporter.length!=32||transcript.length!=32||zero(exporter)||zero(transcript))throw new IllegalArgumentException("session inputs");
        byte[] prk=mac(transcript,exporter);
        try {
            byte[] s=Arrays.copyOf(expand(prk,"ATTO-PROXY-V1/session-id"),16);
            byte[] i=expand(prk,"ATTO-PROXY-V1/ack/initiator"),r=expand(prk,"ATTO-PROXY-V1/ack/responder");
            if(zero(s)||zero(i)||zero(r)||Arrays.equals(i,r))throw new IllegalArgumentException("degenerate keys");
            return new ProxySessionKeysV1(s,i,r);
        } finally { Arrays.fill(prk,(byte)0); }
    }
}
