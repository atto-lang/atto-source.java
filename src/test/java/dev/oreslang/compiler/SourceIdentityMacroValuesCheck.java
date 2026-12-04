package dev.oreslang.compiler;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import static dev.oreslang.compiler.SourceIdentityMacroValues.*;
import static dev.oreslang.compiler.SourceIdentityMacroValues.Binding.*;

/** Host adapter checks, not source parsing, AST emission or guest execution. */
public final class SourceIdentityMacroValuesCheck {
    private static void check(boolean condition) { if (!condition) throw new AssertionError(); }
    private static void uuid(Value actual, String expected) {
        check(actual instanceof UuidValue);
        check(HexFormat.of().formatHex(((UuidValue)actual).networkBytes()).equals(expected.replace("-", "")));
    }
    private static void reject(SourceIdentityRegistry inventory, Runnable r) {
        int size = inventory.size(); long bytes = inventory.retainedPayloadBytes();
        try { r.run(); } catch (IllegalArgumentException e) {
            check(size == inventory.size() && bytes == inventory.retainedPayloadBytes()); return;
        }
        throw new AssertionError("unexpected admission");
    }
    public static void main(String[] args) {
        var inventory = new SourceIdentityRegistry(10000, 1L << 24);
        var adapter = new SourceIdentityMacroValues(inventory);
        var c = SourceIdentityContext.direct("org.example/payments", "src/pay.atto", "payments::process(int)", 42, 16);
        var none = List.<Argument>of();
        var routine = new Id(UUID.fromString("00112233-4455-8677-8899-aabbccddeeff"));
        check(adapter.evaluate(FILE_NAME,c,null,none).equals(new TextValue("pay.atto")));
        check(adapter.evaluate(FILE_PATH,c,null,none).equals(new TextValue("src/pay.atto")));
        check(adapter.evaluate(LINE,c,null,none).equals(new CoordinateValue(42)));
        check(adapter.evaluate(COLUMN,c,null,none).equals(new CoordinateValue(16)));
        uuid(adapter.evaluate(FILE_ID,c,null,none),"573406fc-0622-813b-86d0-874dd2cabd15");
        uuid(adapter.evaluate(ROUTINE_ID,c,null,none),"b6cea729-7a41-822b-bc21-a4668d0d131e");
        uuid(adapter.evaluate(TYPE_ID,c,null,List.of(new TypeKey("payments::Payment"))),"eda960af-0a78-8fb9-9ff6-612d60992bc6");
        uuid(adapter.evaluate(NAMED_ID,c,null,List.of(new Text("payment-service"))),"9fd6bb63-2df4-8bfb-b422-f118b04c466d");
        uuid(adapter.evaluate(NAMESPACED_ID,c,null,List.of(new Text("ab"),new Text("c"))),"e231a104-7da9-8e91-aea8-28571a236324");
        uuid(adapter.evaluate(NAMESPACED_ID,c,null,List.of(new Text("a"),new Text("bc"))),"62ed4e22-7529-8b95-bc01-af36ca9e4853");
        uuid(adapter.evaluate(TRACE,c,null,none),"80c20539-e7e3-8dc8-a9e1-e2bf3320bc9c");
        uuid(adapter.evaluate(TRACE,c.child(0).forward().child(1),null,none),"5a47160c-140a-8c28-b170-799708f1f2d4");
        uuid(adapter.evaluate(TRACE,SourceIdentityContext.direct(c.packageId(),c.path(),c.routineKey(),42,17),null,none),"5897533f-9314-84a7-8deb-7cc698ae124d");
        uuid(adapter.evaluate(TRACE_EXPLICIT,c,null,List.of(new Text("pay.atto"),routine)),"0791b872-a10a-8fd9-91ac-4d52d77bf889");
        uuid(adapter.evaluate(TRACE_LABEL,c,"site-1",List.of(new Text("échec"))),"6b183502-7e64-8369-80c1-2e0c50460a7e");
        uuid(adapter.evaluate(TRACE_LABEL_EXPLICIT,c,"site-2",List.of(new Text("payments.process"),new Text("payment-failed"))),"af397159-6896-82f2-93f6-5e8b1c720966");
        uuid(adapter.evaluate(TRACE_LABEL_FILE,c,"site-3",List.of(new Text("pay.atto"),routine,new Text("payment-failed"))),"2269e4e9-8cc0-8ba7-9435-2c5d6e0209fe");
        uuid(adapter.evaluate(TRACE_LABEL,c,"site-4",List.of(new Text("e\u0301chec"))),"b1b27f51-7b6c-86d0-b48f-39d99f2850eb");
        check(inventory.size()==14);
        reject(inventory,()->adapter.evaluate(TYPE_ID,c,null,List.of(new Text("payments::Payment"))));
        reject(inventory,()->adapter.evaluate(NAMED_ID,c,null,List.of(new TypeKey("payment-service"))));
        reject(inventory,()->adapter.evaluate(TRACE_EXPLICIT,c,null,List.of(new Text("pay.atto"),new Text("not-a-typed-uuid"))));
        reject(inventory,()->adapter.evaluate(TRACE,c,null,List.of(new Text("extra"))));
        reject(inventory,()->adapter.evaluate(TRACE_LABEL,c,null,List.of(new Text("missing-site"))));
        reject(inventory,()->adapter.evaluate(TRACE_LABEL,c,"another-site",List.of(new Text("échec"))));
        reject(inventory,()->adapter.evaluate(FILE_ID,c,"unexpected-site",none));
        reject(inventory,()->adapter.evaluate(null,c,null,none));
        reject(inventory,()->adapter.evaluate(TRACE,null,null,none));
        reject(inventory,()->adapter.evaluate(NAMED_ID,c,null,List.of(new Text(null))));
        reject(inventory,()->adapter.evaluate(TRACE,c,null,null));
        reject(inventory,()->adapter.evaluate(NAMED_ID,c,null,java.util.Arrays.asList((Argument)null)));
        for(int i=0;i<1024;i++) {
            var x=c.child(i); var a=adapter.evaluate(TRACE,x,null,none);
            check(a.equals(adapter.evaluate(TRACE,x.forward(),null,none)));
            byte[] b=((UuidValue)a).networkBytes(); b[0]^=1;
            check(!java.util.Arrays.equals(b,((UuidValue)a).networkBytes()));
        }
        System.out.println("14 UUID vectors, 4 metadata checks, 12 rejection controls, 1024 forwarding/byte immutability cases passed");
    }
}
