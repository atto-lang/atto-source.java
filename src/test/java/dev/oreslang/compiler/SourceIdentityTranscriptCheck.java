package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import static dev.oreslang.compiler.SourceIdentityV1.Domain.*;

/** Cross-backend real-SHA admission transcript; host-only, nonbinding resource caps. */
public final class SourceIdentityTranscriptCheck {
    public static void main(String[] args) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        int admitted=0, rejected=0;
        for (int h=0;h<7776;h++) {
            var inventory=new SourceIdentityRegistry(2,4096);
            int v=h;
            for(int step=0;step<5;step++) {
                int op=v%6; v/=6;
                String outcome;
                int count=inventory.size(); long bytes=inventory.retainedPayloadBytes();
                try {
                    outcome=switch(op) {
                        case 0 -> inventory.register(TRACE_LABEL,"pkg","site1","routine","a").toString();
                        case 1 -> inventory.register(TRACE_LABEL,"pkg","site2","routine","a").toString();
                        case 2 -> inventory.register(NAMED,"pkg",null,"b").toString();
                        case 3 -> inventory.register(NAMED,"pkg",null,"c").toString();
                        case 4 -> inventory.register(NAMED,"pkg",null,"d").toString();
                        case 5 -> inventory.register(TRACE_LABEL,"pkg",null,"routine","a").toString();
                        default -> throw new AssertionError();
                    };
                    admitted++;
                } catch(IllegalArgumentException expected) {
                    if(inventory.size()!=count || inventory.retainedPayloadBytes()!=bytes) throw new AssertionError("rejection mutated inventory");
                    outcome="reject"; rejected++;
                }
                hash.update((h+":"+step+":"+op+":"+outcome+":"+inventory.size()+"\n").getBytes(StandardCharsets.US_ASCII));
            }
        }
        String receipt=HexFormat.of().formatHex(hash.digest());
        if(admitted!=22966 || rejected!=15914 || !receipt.equals("22a089a0ad2d9cff415978ce7bdb2ec530e9460839714da4a0a9acaf93bc10da")) throw new AssertionError(receipt);
        System.out.printf("%d admitted, %d rejected, transcript %s%n",admitted,rejected,receipt);
    }
}
