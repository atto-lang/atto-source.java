package dev.oreslang.compiler;
import java.nio.charset.StandardCharsets;
public class DependencyEvidenceOracle {
    public static void main(String[] args) {
        String unit="src/日本.atto", source="fnc a(): int { return b(); } fnc b(): int { return 42; }\n";
        String[] ids={"a/0","b/0","c/0"};
        for(int mask=0;mask<512;mask++) {
            var graph=new AttoIndexDependencyEvidenceV1();
            StringBuilder facts=new StringBuilder("{\"kind\":\"unit\",\"schema\":\"atto-index-facts-v1\",\"unit\":\"src/日本.atto\",\"source_sha256\":\""+args[0]+"\",\"compiler\":\"atto-source.java\",\"compiler_version\":\"test\",\"outcome\":\"accepted\",\"diagnostic\":null}\n");
            for(int i=2;i>=0;i--) {
                graph.declare(ids[i],true);
                facts.append("{\"kind\":\"function\",\"id\":\"").append(ids[i]).append("\",\"qname\":\"").append((char)('a'+i)).append("\",\"arity\":0,\"owner\":\"top\",\"ret\":\"int\",\"suspends\":false,\"coverage\":\"full\",\"gaps\":[],\"rejected\":null}\n");
            }
            for(int i=8;i>=0;i--) if((mask&(1<<i))!=0) {
                String a=ids[i/3],b=ids[i%3];
                graph.call(a,b,true);graph.call(a,b,true);
                facts.append("{\"kind\":\"call\",\"fn\":\"").append(a).append("\",\"callee\":\"").append(b).append("\",\"call_kind\":\"call\",\"certainty\":\"EXACT\"}\n");
            }
            System.out.writeBytes((graph.bundle(unit,source,facts.toString())+"\n").getBytes(StandardCharsets.UTF_8));
        }
        for(int mode=0;mode<5;mode++) {
            var graph=new AttoIndexDependencyEvidenceV1();
            if(mode!=0) graph.declare("a/0",mode!=1);
            if(mode==2) graph.declare("a/0",true);
            if(mode==3) graph.call("a/0","b/0",true);
            if(mode==4) graph.call("a/0","a/0",false);
            try { graph.bundle(unit,source,"facts"); throw new AssertionError("admitted invalid state "+mode); }
            catch (IllegalArgumentException expected) {}
        }
    }
}
