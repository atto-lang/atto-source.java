package dev.oreslang.compiler;

import java.util.HashSet;
import java.util.UUID;
import static dev.oreslang.compiler.SourceIdentityV1.Domain.*;

/** Host-codec checks only; does not certify source resolver or macro expansion. */
public final class SourceIdentityPathCheck {
    private static final String P = "org.example/payments", R = "payments::process(int)";
    private static final UUID U = UUID.fromString("00112233-4455-8677-8899-aabbccddeeff");
    private static int rejected;
    private static void reject(Runnable f) {
        try { f.run(); } catch (IllegalArgumentException e) { rejected++; return; }
        throw new AssertionError("noncanonical logical path accepted");
    }
    private static void require(boolean b) { if (!b) throw new AssertionError(); }
    public static void main(String[] args) {
        for (String path : new String[]{"", "/a.atto", "a/", "a//b.atto", "./a.atto",
                "a/./b.atto", "../a.atto", "a/../b.atto", "a\\b.atto", "C:/a.atto",
                "c:a.atto", "a\0b.atto", "a/\ud800.atto"}) {
            reject(()->SourceIdentityV1.generate(FILE,P,path));
            reject(()->SourceIdentityV1.generate(TRACE_SITE,P,path,R,42L,16L,new long[0]));
            reject(()->SourceIdentityV1.generate(TRACE_SITE_EXPLICIT,P,"a.atto",U,path,42L,16L,new long[0]));
        }
        var sites = new HashSet<UUID>();
        for (long line=1;line<=16;line++) for (long col=1;col<=16;col++)
            for(long child=0;child<16;child++) {
                UUID v=SourceIdentityV1.generate(TRACE_SITE,P,"src/a.atto",R,line,col,new long[]{child});
                require(sites.add(v));
                require(v.equals(SourceIdentityV1.generate(TRACE_SITE,P,"src/a.atto",R,line,col,new long[]{child})));
            }
        require(sites.size()==4096);
        require(!SourceIdentityV1.generate(FILE,P,"src/A.atto").equals(SourceIdentityV1.generate(FILE,P,"src/a.atto")));
        require(!SourceIdentityV1.generate(FILE,P,"src/é.atto").equals(SourceIdentityV1.generate(FILE,P,"src/e\u0301.atto")));
        require(SourceIdentityV1.generate(FILE,P,"src/pay.atto").toString().equals("573406fc-0622-813b-86d0-874dd2cabd15"));
        require(SourceIdentityV1.generate(TRACE_SITE,P,"src/pay.atto",R,42L,16L,new long[0]).toString().equals("80c20539-e7e3-8dc8-a9e1-e2bf3320bc9c"));
        require(SourceIdentityV1.generate(TRACE_SITE_EXPLICIT,P,"pay.atto",U,"src/pay.atto",42L,16L,new long[0]).toString().equals("0791b872-a10a-8fd9-91ac-4d52d77bf889"));
        System.out.printf("%d rejected paths, %d distinct and repeatable coordinate IDs, 5 regression checks%n",rejected,sites.size());
    }
}
