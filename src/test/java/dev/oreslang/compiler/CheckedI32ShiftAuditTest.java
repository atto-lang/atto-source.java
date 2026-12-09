package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32ShiftAuditTest {
    @TempDir Path root;
    private byte[] compile(String id,String methods) throws Exception {
        Path dir=Files.createDirectory(root.resolve(id));
        Path source=dir.resolve("RtPrimitiveModule.java");
        Files.writeString(source,"public final class RtPrimitiveModule { "+methods+" }");
        var compiler=ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        assertEquals(0,compiler.run(null,null,null,"--release","8","-g:none","-proc:none",
                "-d",dir.toString(),source.toString()));
        return Files.readAllBytes(dir.resolve("RtPrimitiveModule.class"));
    }

    @Test
    void candidateAdmitsCanonicalConstantShiftsButDefaultAuditDoesNot() throws Exception {
        StringBuilder methods=new StringBuilder();
        for(int k=1;k<=30;k++) methods.append("public static int s").append(k)
            .append("(int x){return x << ").append(k).append(";}");
        byte[] bytes=compile("positive",methods.toString());
        assertEquals(30,RealtimeClassfileAudit.auditCheckedStrengthReduction(bytes).verifiedMethods());
        assertThrows(IllegalArgumentException.class,()->RealtimeClassfileAudit.audit(bytes));
    }

    @Test
    void candidateDeniesNoncanonicalAndBranchTargetShifts() throws Exception {
        String[] bodies={
            "public static int s(int x,int k){return x << k;}",
            "public static int s(int x){return x << 31;}",
            "public static int s(int x){return x << 0;}",
            "public static int s(int x){return x >> 1;}",
            "public static int s(int x,boolean b){return x << (b?1:2);}"
        };
        for(int i=0;i<bodies.length;i++) {
            byte[] bytes=compile("negative-"+i,bodies[i]);
            assertThrows(IllegalArgumentException.class,
                ()->RealtimeClassfileAudit.auditCheckedStrengthReduction(bytes),bodies[i]);
        }
    }
}
