package dev.oreslang.runtime.persistence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.text.Normalizer;
import java.util.Base64;
import java.util.HexFormat;

/** Host-only verifier for the pinned Node delivery receipt v1 format. */
public final class DeliveryReceiptProof {
    private DeliveryReceiptProof() {}
    private static boolean validId(String s) {
        return s != null && !s.isEmpty() && s.getBytes(StandardCharsets.UTF_8).length <= 128
            && Normalizer.isNormalized(s, Normalizer.Form.NFC)
            && s.codePoints().noneMatch(c -> c < 32 || c == 127 || (c >= 0xd800 && c <= 0xdfff));
    }
    private static String q(String s) {return "\""+s.replace("\\","\\\\").replace("\"","\\\"")+"\"";}
    private static String key(String tenant,String actor,String state,String op,int ordinal,String consumer) {
        if(!validId(tenant)||!validId(actor)||!validId(state)||!validId(op)||!validId(consumer)||ordinal<0||ordinal>=256)throw new IllegalArgumentException("INVALID_DELIVERY_IDENTITY");
        return "["+q(tenant)+","+q(actor)+","+q(state)+","+q(op)+","+ordinal+","+q(consumer)+"]";
    }
    public static String digest(String tenant,String actor,String state,String op,int ordinal,String consumer,byte[] payload) throws java.security.GeneralSecurityException {
        if(payload==null||payload.length>1048576)throw new IllegalArgumentException("INVALID_PAYLOAD");
        String body="[\"atto.delivery.message.v1\","+key(tenant,actor,state,op,ordinal,consumer)+","+q(Base64.getEncoder().encodeToString(payload))+"]";
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
    }
    public static boolean verify(PublicKey publicKey,String tenant,String actor,String state,String op,int ordinal,String consumer,byte[] payload,boolean duplicate,String claimedDigest,String signature) {
        if(publicKey==null||signature==null||signature.length()!=88||claimedDigest==null||!claimedDigest.matches("[0-9a-f]{64}"))return false;
        try {
            String actual=digest(tenant,actor,state,op,ordinal,consumer,payload);
            if(!actual.equals(claimedDigest))return false;
            byte[] sig=Base64.getDecoder().decode(signature);
            if(sig.length!=64||!Base64.getEncoder().encodeToString(sig).equals(signature))return false;
            String body="[\"atto.delivery.receipt.v1\","+key(tenant,actor,state,op,ordinal,consumer)+","+q(actual)+","+duplicate+"]";
            Signature verifier=Signature.getInstance("Ed25519");verifier.initVerify(publicKey);verifier.update(body.getBytes(StandardCharsets.UTF_8));return verifier.verify(sig);
        }catch(java.security.GeneralSecurityException|IllegalArgumentException e){return false;}
    }
}
