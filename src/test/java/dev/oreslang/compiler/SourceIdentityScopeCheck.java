package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static dev.oreslang.compiler.SourceIdentityMacroValues.*;
import static dev.oreslang.compiler.SourceIdentityMacroValues.Binding.*;

/** Host verification of routine-independent calls and static trace overload selection. */
public final class SourceIdentityScopeCheck {
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid scope or overload admitted");
    }
    public static void main(String[] args) {
        var inventory = new SourceIdentityRegistry(64, 1L << 20);
        var adapter = new SourceIdentityMacroValues(inventory);
        var outer = SourceIdentityContext.direct("org.example/payments", "src/pay.atto", null, 42, 16);
        var inner = SourceIdentityContext.direct(outer.packageId(), outer.path(), "payments::process(int)",42,16);
        var none = List.<Argument>of();
        var id = new Id(UUID.fromString("00112233-4455-8677-8899-aabbccddeeff"));
        var text = new Text("pay.atto");
        var label = new Text("failed");
        var type = new TypeKey("payments::Payment");
        record Call(Binding binding, String site, List<Argument> args) {}
        var independent = List.of(new Call(FILE_NAME,null,none),new Call(FILE_PATH,null,none),
                new Call(LINE,null,none),new Call(COLUMN,null,none),new Call(FILE_ID,null,none),
                new Call(TYPE_ID,null,List.of(type)),new Call(NAMED_ID,null,List.of(label)),
                new Call(NAMESPACED_ID,null,List.of(text,label)),
                new Call(TRACE_EXPLICIT,null,List.of(text,id)),
                new Call(TRACE_LABEL_EXPLICIT,"a",List.of(text,label)),
                new Call(TRACE_LABEL_FILE,"b",List.of(text,id,label)));
        for (var call : independent)
            require(adapter.evaluate(call.binding(),outer,call.site(),call.args())
                    .equals(adapter.evaluate(call.binding(),inner,call.site(),call.args())));
        int before=inventory.size(); long bytes=inventory.retainedPayloadBytes();
        reject(()->adapter.evaluate(ROUTINE_ID,outer,null,none));
        reject(()->adapter.evaluate(TRACE,outer,null,none));
        reject(()->adapter.evaluate(TRACE_LABEL,outer,"c",List.of(label)));
        require(inventory.size()==before && inventory.retainedPayloadBytes()==bytes);
        require(outer.child(1).forward().routineKey()==null);
        reject(()->SourceIdentityContext.direct("pkg","src/pay.atto","",42,16));
        reject(()->SourceIdentityContext.direct("pkg","src/pay.atto",null,0,16));
        reject(()->SourceIdentityContext.direct("pkg","/abs",null,42,16));
        Argument[] kinds={text,id,type}; int admitted=0,rejected=0;
        for(int n=0;n<=3;n++) {
            int count=1; for(int i=0;i<n;i++) count*=3;
            for(int k=0;k<count;k++) {
                int v=k; var list=new ArrayList<Argument>(); String signature="";
                for(int i=0;i<n;i++) { int q=v%3; v/=3; list.add(kinds[q]); signature+="sit".charAt(q); }
                Binding expected=switch(signature) {
                    case "" -> TRACE; case "s" -> TRACE_LABEL; case "si" -> TRACE_EXPLICIT;
                    case "ss" -> TRACE_LABEL_EXPLICIT; case "sis" -> TRACE_LABEL_FILE; default -> null;
                };
                if(expected==null) { reject(()->traceBinding(list)); rejected++; }
                else { require(traceBinding(list)==expected); admitted++; }
            }
        }
        require(admitted==5 && rejected==35);
        require(traceBinding(List.of(text,new Text(id.value().toString())))==TRACE_LABEL_EXPLICIT);
        reject(()->traceBinding(null));
        reject(()->traceBinding(java.util.Arrays.asList((Argument)null)));
        reject(()->traceBinding(List.of(text,id,label,type)));
        System.out.printf("%d scope-independent bindings; 3 routine-only rejections; %d accepted/%d rejected overload shapes; 7 additional controls passed%n", independent.size(),admitted,rejected);
    }
}
