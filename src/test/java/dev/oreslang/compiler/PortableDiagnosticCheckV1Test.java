package dev.oreslang.compiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

final class PortableDiagnosticCheckV1Test {
    @TempDir Path root;
    private record Result(int status,String stderr){}
    private Result run(String name,String source) throws Exception {
        Path path=root.resolve(name);
        if(source!=null)Files.writeString(path,source,StandardCharsets.UTF_8);
        var buffer=new ByteArrayOutputStream();
        int status;
        try(var err=new PrintStream(buffer,true,StandardCharsets.UTF_8)){
            status=PortableDiagnosticCheckV1.run(new String[]{"--diagnostic-format=jsonl","--check",path.toString()},err);
        }
        return new Result(status,buffer.toString(StandardCharsets.UTF_8));
    }
    @Test void pairedAndUnicodeSource() throws Exception {
        assertEquals(new Result(0,""),run("valid.atto","pub fnc main(): int {\n  return 42;\n}\n"));
        for(String source:new String[]{
            "pub fnc main(): int {\n  return nonexistent_symbol;\n}\n",
            "// é 😀\r\npub fnc main(): int {\r\n  return nonexistent_symbol;\r\n}\r\n"
        }){
            int start=source.substring(0,source.indexOf("nonexistent_symbol")).getBytes(StandardCharsets.UTF_8).length;
            String expected="{\"schemaVersion\":1,\"code\":\"ATTO-E-NAME-UNRESOLVED\",\"severity\":\"error\",\"phase\":\"resolve\",\"message\":\"Cannot resolve name 'nonexistent_symbol'.\",\"subject\":\"nonexistent_symbol\",\"primary\":{\"file\":\"unresolved.atto\",\"startByte\":"+start+",\"endByte\":"+(start+18)+"},\"related\":[],\"fixes\":[]}\n";
            assertEquals(new Result(1,expected),run("unresolved.atto",source));
        }
    }
    @Test void infrastructureAndUnsupportedNeverQualifyAsNameError() throws Exception {
        var missing=run("missing_file.atto",null);
        assertEquals(2,missing.status());
        assertTrue(missing.stderr().contains("\"code\":\"ATTO-E-IO\""));
        assertFalse(missing.stderr().contains("missing_file"));
        var syntax=run("syntax.atto","pub fnc main(): int { return ; }");
        assertEquals(2,syntax.status());
        assertTrue(syntax.stderr().contains("\"code\":\"ATTO-E-CAPABILITY-UNSUPPORTED\""));
    }

    @Test void malformedSourceTransportNeverQualifies() throws Exception {
        String valid="pub fnc main(): int { return 42; }";
        for(String source:new String[]{
            "\uFEFF"+valid,
            "// \0 comment\n"+valid,
            "// \0 comment\npub fnc main(): int { return nonexistent_symbol; }"
        }){
            var result=run("invalid_transport.atto",source);
            assertEquals(2,result.status());
            assertTrue(result.stderr().contains("\"code\":\"ATTO-E-IO\""));
            assertEquals(1,result.stderr().lines().count());
            assertEquals(source,Files.readString(root.resolve("invalid_transport.atto")));
        }
    }
}
