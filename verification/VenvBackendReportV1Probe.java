// Independent Java 17 wire reference. Match is metadata only.
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
public final class VenvBackendReportV1Probe {
    static final List<String> BACKENDS=List.of("rs","java","llvm","forge","wasm","net","cranelift","js");
    static final String[] KEYS={"backend=","lock_sha256=","artifact_sha256=","runtime_abi=","memory_abi=","version=","source_commit=","host=","target=","effective_stack_bytes=","effective_continuation_bytes=","effective_heap32_bytes=","guest_aot=","guest_zero_gc="};
    static final BigInteger MAX=BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE), HEAP=BigInteger.ONE.shiftLeft(32);
    static boolean digest(String s,int n){return s.length()==n&&s.matches("[0-9a-f]+")&&!s.matches("0+");}
    static boolean token(String s){return s.length()<=128&&s.matches("[a-z0-9](?:[a-z0-9_.+\\-]*[a-z0-9])?");}
    static BigInteger number(String s){if(s.length()>20||!s.matches("0|[1-9][0-9]*"))throw new IllegalArgumentException();BigInteger n=new BigInteger(s);if(n.compareTo(MAX)>0)throw new IllegalArgumentException();return n;}
    static String[] parse(byte[] bytes){
        if(bytes.length==0||bytes.length>2048||bytes[bytes.length-1]!=10)return null;
        for(byte x:bytes)if(x<0||x==13)return null;
        String[] lines=new String(bytes,StandardCharsets.US_ASCII).split("\n",-1);
        if(lines.length!=16||!lines[0].equals("atto-backend-report-v1")||!lines[15].isEmpty())return null;
        String[] f=new String[14];
        for(int i=0;i<f.length;i++){if(!lines[i+1].startsWith(KEYS[i]))return null;f[i]=lines[i+1].substring(KEYS[i].length());}
        if(!BACKENDS.contains(f[0])||!digest(f[1],64)||!digest(f[2],64)||!digest(f[6],40))return null;
        for(int i:new int[]{3,4,5,7,8})if(!token(f[i]))return null;
        try{BigInteger a=number(f[9]),b=number(f[10]),c=number(f[11]);if(c.compareTo(HEAP)>0||a.add(b).add(c).compareTo(MAX)>0)return null;}catch(IllegalArgumentException e){return null;}
        for(int i:new int[]{12,13})if(!f[i].equals("true")&&!f[i].equals("false"))return null;
        return f;
    }
    static String compare(String[] e,String[] a){for(int i=0;i<12;i++)if(!e[i].equals(a[i]))return "MISMATCH";for(int i=12;i<14;i++)if(e[i].equals("true")&&!a[i].equals("true"))return "MISMATCH";return "MATCH";}
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("fixture directory required");
        int count=0,match=0,mismatch=0,invalid=0;
        for(String b:BACKENDS){String[] expected=null;int n=0;for(String row:Files.readAllLines(Path.of(args[0],b+".tsv"),StandardCharsets.US_ASCII)){
            String[] cols=row.split("\t",-1);if(cols.length!=3)throw new IllegalArgumentException("bad fixture");
            String[] actual=parse(HexFormat.of().parseHex(cols[2]));if(n==0){if(!cols[0].equals("exact")||actual==null||!actual[0].equals(b))throw new IllegalStateException("bad baseline");expected=actual;}
            String got=actual==null?"INVALID":compare(expected,actual);if(!got.equals(cols[1]))throw new IllegalStateException(b+"/"+cols[0]+" expected "+cols[1]+" got "+got);
            n++;count++;switch(got){case "MATCH"->match++;case "MISMATCH"->mismatch++;case "INVALID"->invalid++;default->throw new IllegalStateException();}
        }if(n!=34)throw new IllegalStateException("fixture count");}
        if(count!=272||match!=8||mismatch!=112||invalid!=152)throw new IllegalStateException("total mismatch");
        System.out.printf("JAVA cases=%d match=%d mismatch=%d invalid=%d execution_authority=none%n",count,match,mismatch,invalid);
    }
}
