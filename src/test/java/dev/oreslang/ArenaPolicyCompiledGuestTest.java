package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ArenaPolicyCompiledGuestTest {
    @TempDir Path temp;
    private static String pinned(String path, String expected) throws Exception {
        byte[] bytes=Files.readAllBytes(Path.of(path));
        var digest=MessageDigest.getInstance("SHA-1");
        digest.update(("blob "+bytes.length+"\0").getBytes(StandardCharsets.US_ASCII));
        assertEquals(expected,HexFormat.of().formatHex(digest.digest(bytes)),path);
        return new String(bytes,StandardCharsets.UTF_8);
    }
    private void execute(String name,String source,int expected) throws Exception {
        Path guest=temp.resolve(name+".atto");
        Files.writeString(guest,source);
        LinkedProgramRunner.validate(guest,Map.of());
        var result=LinkedProgramRunner.runWithExitStatus(guest,IsolatePolicy.developer(),
                ExecutionProfile.serverJit(),new ByteArrayOutputStream(),new ByteArrayOutputStream());
        assertEquals(expected,result.exitStatus(),name);
    }
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="atto.arena.corpus.dir",matches=".+")
    void sharedDifferentialCorpus() throws Exception {
        String prefix=String.join("\n",
            pinned("vendor/atto-stdlib/upstream/stdlib/core/policy/arena_limits.atto","3ae9beff5871758b77ed2dfd8ee6e28971dea4bf"),
            pinned("vendor/atto-stdlib/upstream/stdlib/alloc/policy/arena_lifecycle.atto","1e95189c87762a4698f6da2a040dbacd2b14a7fa"));
        Path corpus=Path.of(System.getProperty("atto.arena.corpus.dir"));
        int tested=0;
        for(int start=0;start<352;start+=16){
            String batch=Files.readString(corpus.resolve("batch-"+start+".atto"));
            assertEquals(16,batch.lines().filter(line->line.stripLeading().startsWith("if ")).count());
            execute("differential-"+start,prefix+"\n"+batch,100);
            tested+=16;
        }
        assertEquals(352,tested);
        System.out.println("JAVA_ARENA_POLICY_DIFFERENTIAL_PASS cases="+tested);
    }
    @Test void exactSharedPolicyAndWrongOracle() throws Exception {
        String source=String.join("\n",
            pinned("vendor/atto-stdlib/upstream/stdlib/core/policy/arena_limits.atto","3ae9beff5871758b77ed2dfd8ee6e28971dea4bf"),
            pinned("vendor/atto-stdlib/upstream/stdlib/alloc/policy/arena_lifecycle.atto","1e95189c87762a4698f6da2a040dbacd2b14a7fa"),
            pinned("tests/fixtures/arena-quota-lifecycle-guest.atto","2b1eb28f07b792f2727abe9a5691849f024e304a"));
        String marker="arena_end_offset(0, 0, 1, 0) != 0";
        assertEquals(2,source.split(java.util.regex.Pattern.quote(marker),-1).length);
        execute("policy",source,100);
        execute("wrong",source.replace(marker,"arena_end_offset(0, 0, 1, 0) != 1"),1);
        System.out.println("JAVA_ARENA_POLICY_GUEST_PASS assertions=56 wrong_oracle=1");
    }
}
