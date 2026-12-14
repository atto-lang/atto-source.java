import java.io.*;
import java.nio.charset.*;
import java.util.*;
public class IndexEmissionOracle {
    public record Emission(String facts, boolean accepted) {
        public int exitStatus() { return accepted ? 0 : 1; }
    }
    static int publish(Emission emission) {
        System.out.writeBytes(emission.facts().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        System.out.flush();
        return System.out.checkError() ? 1 : emission.exitStatus();
    }
    static void check(boolean ok, String label) { if(!ok) throw new AssertionError(label); }
    public static void main(String[] args) throws Exception {
        PrintStream original=System.out;
        int n=0;
        String[] facts={"", "{\"outcome\":\"accepted\"}\n", "{\"outcome\":\"rejected\"}\n", "{\"unit\":\"日本/π/😀.atto\"}\n", "{\"unit\":\"e\u0301.atto\"}\n", "\"\\\n"};
        for (boolean accepted : new boolean[]{false,true})
            for (Charset charset : List.of(StandardCharsets.UTF_8, StandardCharsets.US_ASCII, StandardCharsets.ISO_8859_1, StandardCharsets.UTF_16BE))
                for (int fault=0;fault<3;fault++) for (String data:facts) {
                    var captured=new ByteArrayOutputStream();
                    int mode=fault;
                    OutputStream out=new OutputStream(){
                        @Override public void write(int b) throws IOException { if(mode==1) throw new IOException("write"); captured.write(b); }
                        @Override public void flush() throws IOException { if(mode==2) throw new IOException("flush"); }
                    };
                    try(var p=new PrintStream(out,false,charset)){
                        System.setOut(p);
                        int status=publish(new Emission(data,accepted));
                        check(status==(((mode==0 || (mode==1 && data.isEmpty())) && accepted)?0:1),"status mismatch");
                        if(mode==0) check(Arrays.equals(captured.toByteArray(),data.getBytes(StandardCharsets.UTF_8)),"wrong bytes");
                        n++;
                    } finally {System.setOut(original);}
                }
        System.out.println(n+" isolated publication/status cases passed");
    }
}
