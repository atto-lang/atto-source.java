package dev.oreslang.runtime.persistence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

public final class DeliveryReceiptProofTestMain {
    private DeliveryReceiptProofTestMain() {}
    private static byte[] dec(String s){return Base64.getDecoder().decode(s);}
    private static void check(boolean ok){if(!ok)throw new AssertionError("RECEIPT_VECTOR_FAILED");}
    public static void main(String[] args) throws Exception {
        int count=0;
        for(String line:Files.readAllLines(Path.of(args[0]),StandardCharsets.UTF_8)){
            String[] f=line.split("\t",-1);check(f.length==7);
            PublicKey key=KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(dec(f[0])));
            String actor=new String(dec(f[1]),StandardCharsets.UTF_8);int ordinal=Integer.parseInt(f[2]);byte[] payload=dec(f[3]);boolean duplicate=Boolean.parseBoolean(f[4]);
            check(DeliveryReceiptProof.digest("t",actor,"main","op",ordinal,"sink",payload).equals(f[5]));
            check(DeliveryReceiptProof.verify(key,"t",actor,"main","op",ordinal,"sink",payload,duplicate,f[5],f[6]));
            check(!DeliveryReceiptProof.verify(key,"t",actor,"main","op",ordinal,"other",payload,duplicate,f[5],f[6]));
            check(!DeliveryReceiptProof.verify(key,"t",actor,"main","op",ordinal,"sink",payload,!duplicate,f[5],f[6]));
            check(!DeliveryReceiptProof.verify(key,"t",actor,"main","op",ordinal,"sink",payload,duplicate,f[5],f[6].substring(0,87)+"!"));
            count++;
        }
        check(count==12);System.out.println("PASS 12 Node/Java receipt vectors; 36 tampering controls rejected");
    }
}
