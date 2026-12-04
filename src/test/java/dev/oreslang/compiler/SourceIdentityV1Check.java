package dev.oreslang.compiler;
import java.util.UUID;
import static dev.oreslang.compiler.SourceIdentityV1.Domain.*;
public final class SourceIdentityV1Check {
    static final String P = "org.example/payments", R = "payments::process(int)", F = "src/pay.atto";
    static final UUID U = UUID.fromString("00112233-4455-8677-8899-aabbccddeeff");
    static int count;
    static void check(String expected, SourceIdentityV1.Domain d, Object... fields) {
        UUID actual = SourceIdentityV1.generate(d,P,fields);
        if (!actual.toString().equals(expected) || actual.version()!=8 || actual.variant()!=2) throw new AssertionError(d+": "+actual);
        count++;
    }
    static void reject(Runnable f) { try { f.run(); } catch (IllegalArgumentException ok) { count++; return; } throw new AssertionError("accepted invalid input"); }
    public static void main(String[] args) {
        check("9fd6bb63-2df4-8bfb-b422-f118b04c466d", NAMED,"payment-service");
        check("e231a104-7da9-8e91-aea8-28571a236324", NAMED_NS,"ab","c");
        check("62ed4e22-7529-8b95-bc01-af36ca9e4853", NAMED_NS,"a","bc");
        check("573406fc-0622-813b-86d0-874dd2cabd15", FILE,F);
        check("b6cea729-7a41-822b-bc21-a4668d0d131e", ROUTINE,R);
        check("eda960af-0a78-8fb9-9ff6-612d60992bc6", TYPE,"payments::Payment");
        check("80c20539-e7e3-8dc8-a9e1-e2bf3320bc9c", TRACE_SITE,F,R,42L,16L,new long[0]);
        check("5897533f-9314-84a7-8deb-7cc698ae124d", TRACE_SITE,F,R,42L,17L,new long[0]);
        check("5a47160c-140a-8c28-b170-799708f1f2d4", TRACE_SITE,F,R,42L,16L,new long[]{0,1});
        check("0791b872-a10a-8fd9-91ac-4d52d77bf889", TRACE_SITE_EXPLICIT,"pay.atto",U,F,42L,16L,new long[0]);
        check("6b183502-7e64-8369-80c1-2e0c50460a7e", TRACE_LABEL,R,"échec");
        check("af397159-6896-82f2-93f6-5e8b1c720966", TRACE_LABEL_EXPLICIT,"payments.process","payment-failed");
        check("2269e4e9-8cc0-8ba7-9435-2c5d6e0209fe", TRACE_LABEL_FILE,"pay.atto",U,"payment-failed");
        check("b1b27f51-7b6c-86d0-b48f-39d99f2850eb", TRACE_LABEL,R,"e\u0301chec");
        reject(()->SourceIdentityV1.generate(NAMED,"","x"));
        reject(()->SourceIdentityV1.generate(NAMED,P,"\ud800"));
        reject(()->SourceIdentityV1.generate(NAMED,P,""));
        reject(()->SourceIdentityV1.generate(NAMED,P,42L));
        reject(()->SourceIdentityV1.generate(NAMED,P,"x","y"));
        reject(()->SourceIdentityV1.generate(TRACE_SITE,P,F,R,0L,16L,new long[0]));
        reject(()->SourceIdentityV1.generate(TRACE_SITE,P,F,R,42L,0x100000000L,new long[0]));
        reject(()->SourceIdentityV1.generate(TRACE_SITE,P,F,R,42L,16L,new long[]{-1}));
        reject(()->SourceIdentityV1.generate(NAMED,P,"x".repeat(SourceIdentityV1.MAX_PREIMAGE_BYTES)));
        reject(()->SourceIdentityV1.generate(TRACE_LABEL_FILE,P,F,U.toString(),"x"));
        System.out.println(count+" checks passed (14 UUID known answers, 10 rejection controls)");
    }
}
