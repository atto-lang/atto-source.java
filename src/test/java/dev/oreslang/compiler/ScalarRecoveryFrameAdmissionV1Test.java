package dev.oreslang.compiler;

import dev.oreslang.OresLanguage;
import dev.oreslang.nodes.OresEvalRootNode;
import java.util.ArrayList;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ScalarRecoveryFrameAdmissionV1Test {
    @Test void exhaustiveBoundedRecoverySelectionAndRetirementLayout() {
        int outcomes=0,unhandled=0;
        for(int n=1;n<=8;n++) for(int mask=0;mask<(1<<n);mask++) {
            var hs=new ArrayList<ScalarRecoveryFrameAdmissionV1.Handler>();
            for(int i=0;i<n;i++) hs.add(new ScalarRecoveryFrameAdmissionV1.Handler(i+1,(mask&(1<<i))!=0));
            var normal=ScalarRecoveryFrameAdmissionV1.plan(hs,false,42,n*8);
            assertEquals(42,normal.result());assertTrue(normal.visited().isEmpty());
            assertEquals(n*8,normal.stackBytes());
            for(int i=0;i<n;i++) {
                assertEquals(i,normal.captures().get(i).owner());
                assertEquals(i*8,normal.captures().get(i).offset());
            }
            int eligible=((1<<n)-1)^mask;
            int budget=n*8;
            if(eligible==0) {
                assertThrows(IllegalArgumentException.class,()->ScalarRecoveryFrameAdmissionV1.plan(hs,true,0,budget));
                unhandled++;
            } else {
                int newest=31-Integer.numberOfLeadingZeros(eligible);
                var raised=ScalarRecoveryFrameAdmissionV1.plan(hs,true,0,budget);
                assertEquals(newest+1,raised.result());
                var order=new ArrayList<Integer>();
                for(int i=n-1;i>=newest;i--)order.add(i);
                assertEquals(order,raised.visited());
                assertEquals(n*8,raised.stackBytes());
            }
            assertThrows(IllegalArgumentException.class,()->ScalarRecoveryFrameAdmissionV1.plan(hs,false,42,budget-1));
            outcomes++;
        }
        assertEquals(510,outcomes);assertEquals(8,unhandled);
        System.out.println("SCALAR_RECOVERY_FRAME_PASS masks=510 normal=510 resolved=502 unhandled=8");
    }
    private static final String PREFIX = """
            pub fnc main(): int {
                recover (|int value| -> |err, cursor| -> { return value; })(5);
                recover (|int value| -> |err, cursor| -> { return value; })(7);
            """;
    @Test void checkedSourceAndExistingGuestAgreeForClosedRecovery() throws Exception {
        for(String end:List.of("return 42; }","raise! new Error(\"original\"); }")) {
            String source=PREFIX+end;
            var plan=ScalarRecoveryFrameAdmissionV1.lower(source,16);
            boolean raised=end.startsWith("raise");
            assertEquals(raised?7:42,plan.result());
            assertEquals(raised?List.of(1):List.of(),plan.visited());
            try(var ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                var result=ctx.parse(Source.newBuilder(OresLanguage.ID,source,"scalar-recovery-frame.atto")
                        .mimeType(OresLanguage.MIME_TYPE).build()).execute(OresEvalRootNode.INVOKE_PUBLIC_COMMAND,"main");
                assertEquals(plan.result(),result.asLong());
            }
        }
    }
    @Test void sourceCannotSilentlyWidenRecoveryOrStorageProfile() {
        assertThrows(IllegalArgumentException.class,()->ScalarRecoveryFrameAdmissionV1.lower(PREFIX+"return 42; }",15));
        assertThrows(IllegalArgumentException.class,()->ScalarRecoveryFrameAdmissionV1.lower(
                "pub fnc unrelated(): int { return 1; } "+PREFIX+"return 42; }",16));
        assertThrows(IllegalArgumentException.class,()->ScalarRecoveryFrameAdmissionV1.lower(
                "define class Error as pub let string message; pub let int extra; end "+PREFIX+"return 42; }",16));
        for(String end:List.of("throw! new Error(\"original\"); }","panic! new Error(\"original\"); }"))
            assertThrows(IllegalArgumentException.class,()->ScalarRecoveryFrameAdmissionV1.lower(PREFIX+end,16));
        assertThrows(IllegalArgumentException.class,()->ScalarRecoveryFrameAdmissionV1.lower(
                (PREFIX+"return 42; }").replace("return value;","return 99;"),16));
    }
}
