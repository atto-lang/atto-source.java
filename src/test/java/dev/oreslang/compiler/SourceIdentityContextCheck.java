package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** Executable host model checks; no compiler macro expansion or guest claim. */
public final class SourceIdentityContextCheck {
    private static final String PKG = "org.example/payments", ROUTINE = "payments::process(int)";
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid context admitted");
    }
    public static void main(String[] args) {
        var direct = SourceIdentityContext.direct(PKG,"src/pay.atto",ROUTINE,42,16);
        require(direct.fileName().equals("pay.atto"));
        require(direct.fileId().toString().equals("573406fc-0622-813b-86d0-874dd2cabd15"));
        require(direct.routineId().toString().equals("b6cea729-7a41-822b-bc21-a4668d0d131e"));
        require(direct.traceId().toString().equals("80c20539-e7e3-8dc8-a9e1-e2bf3320bc9c"));
        require(direct.child(0).forward().child(1).traceId().toString().equals("5a47160c-140a-8c28-b170-799708f1f2d4"));
        require(direct.explicitTraceId("payments.process","payment-failed").toString().equals("af397159-6896-82f2-93f6-5e8b1c720966"));
        var mutable = new ArrayList<>(List.of(0L,1L));
        var snapshot = new SourceIdentityContext(PKG,"src/pay.atto",ROUTINE,42,16,mutable);
        mutable.set(0,9L);
        require(snapshot.equals(direct.child(0).child(1)));
        require(snapshot.hashCode()==direct.child(0).child(1).hashCode());
        int cases=0;
        var ids = new HashSet<UUID>();
        for (int line=1;line<=8;line++) for (int col=1;col<=8;col++) {
            var c = SourceIdentityContext.direct(PKG,"src/pay.atto",ROUTINE,line,col);
            for (int a=0;a<8;a++) for (int b=0;b<8;b++) {
                var generated=c.child(a).child(b);
                var forwarded=c.forward().child(a).forward().child(b).forward();
                require(generated.equals(forwarded));
                require(generated.traceId().equals(forwarded.traceId()));
                require(ids.add(generated.traceId()));
                require(generated.labeledTraceId("failed").equals(direct.labeledTraceId("failed")));
                require(generated.explicitTraceId("payments.process","failed").equals(direct.explicitTraceId("payments.process","failed")));
                cases++;
            }
        }
        require(cases==4096 && ids.size()==cases);
        var moved = SourceIdentityContext.direct(PKG,"elsewhere/renamed.atto","renamed::process(int)",100,2);
        require(!moved.traceId().equals(direct.traceId()));
        require(!moved.labeledTraceId("failed").equals(direct.labeledTraceId("failed")));
        require(moved.explicitTraceId("payments.process","failed").equals(direct.explicitTraceId("payments.process","failed")));
        require(!SourceIdentityContext.direct("other/pkg","src/pay.atto",ROUTINE,42,16).explicitTraceId("payments.process","failed").equals(direct.explicitTraceId("payments.process","failed")));
        reject(()->direct.child(-1));
        reject(()->direct.child(0x100000000L));
        reject(()->SourceIdentityContext.direct(PKG,"/absolute.atto",ROUTINE,42,16));
        reject(()->SourceIdentityContext.direct(PKG,"src/pay.atto",ROUTINE,0,16));
        reject(()->new SourceIdentityContext(PKG,"src/pay.atto",ROUTINE,42,16,null));
        reject(()->direct.labeledTraceId(""));
        System.out.printf("%d coordinate/expansion tuples: forwarding, uniqueness and label stability; 6 invalid inputs rejected; 12 additional assertions passed%n",cases);
    }
}
