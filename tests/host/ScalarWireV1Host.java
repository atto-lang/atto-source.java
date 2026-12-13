// HOST_ONLY scalar interchange candidate. Not native FFI or compiler integration.
import java.io.BufferedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.OptionalLong;
import java.util.Optional;
public final class ScalarWireV1Host {
    private static final long EXP=0x7ff0000000000000L,FRAC=0x000fffffffffffffL,CANON=0x7ff8000000000000L;
    private static void check(boolean ok){if(!ok)throw new AssertionError("scalar wire invariant");}
    private static byte[] encode(long x){
        if((x&EXP)==EXP&&(x&FRAC)!=0)x=CANON;
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(x).array();
    }
    private static OptionalLong decode(byte[] b){
        if(b.length!=8)return OptionalLong.empty();
        long x=ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getLong();
        return Arrays.equals(encode(x),b)?OptionalLong.of(x):OptionalLong.empty();
    }
    private static Optional<Boolean> bool(int b){return b<2?Optional.of(b==1):Optional.empty();}
    public static void main(String[] args) throws Exception {
        check(args.length==2);
        for(int i=0;i<256;i++){var v=bool(i);check(v.isPresent()==(i<2));if(v.isPresent())check(v.get()==(i==1));}
        int count=0,changed=0;
        try(var records=new BufferedOutputStream(Files.newOutputStream(Path.of(args[0])));
            var outcomes=new BufferedOutputStream(Files.newOutputStream(Path.of(args[1])))){
            for(long sign=0;sign<2;sign++)for(long e=0;e<2048;e++)
                for(long f:new long[]{0,1,2,(1L<<51)-1,1L<<51,(1L<<51)+1,FRAC}){
                    long x=(sign<<63)|(e<<52)|f,want=e==2047&&f!=0?CANON:x;
                    byte[] b=encode(x);
                    check(decode(b).orElseThrow()==want&&Arrays.equals(encode(want),b));
                    var v=decode(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(x).array());
                    check(v.isPresent()==(x==want));if(v.isPresent())check(v.getAsLong()==x);else changed++;
                    records.write(b);outcomes.write(v.isPresent()?1:0);count++;
                }
        }
        check(count==28672&&changed==11);
        check(Arrays.equals(encode(1L<<63),new byte[]{0,0,0,0,0,0,0,(byte)128}));
        check(Arrays.equals(encode(CANON),new byte[]{0,0,0,0,0,0,(byte)248,127}));
        for(int n=0;n<16;n++)if(n!=8)check(decode(new byte[n]).isEmpty());
        System.out.println("SCALAR_WIRE_REFERENCE_PASS bool=256 f64=28672 noncanonical=11");
    }
}
