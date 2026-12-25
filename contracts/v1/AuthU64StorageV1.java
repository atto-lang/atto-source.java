import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;

/** Standalone canonical storage codec, not a persistence adapter. */
public final class AuthU64StorageV1 {
    static byte[] encode(long bits) { return ByteBuffer.allocate(8).putLong(bits).array(); }
    static long decode(byte[] bytes) {
        if (bytes == null || bytes.length != 8) throw new IllegalArgumentException("u64 width");
        return ByteBuffer.wrap(bytes).getLong();
    }
    static void require(boolean ok) { if (!ok) throw new AssertionError("u64 codec"); }
    public static void main(String[] args) {
        long[] values={0,1,Long.MAX_VALUE,Long.MIN_VALUE,-2,-1};
        String[] hex={"0000000000000000","0000000000000001","7fffffffffffffff","8000000000000000","fffffffffffffffe","ffffffffffffffff"};
        for(int i=0;i<values.length;i++) {
            require(HexFormat.of().formatHex(encode(values[i])).equals(hex[i]));
            require(decode(encode(values[i]))==values[i]);
            for(long b:values) require(Integer.signum(Arrays.compareUnsigned(encode(values[i]),encode(b)))==Long.compareUnsigned(values[i],b));
        }
        for(int n:new int[]{0,7,9}) {
            try { decode(new byte[n]); throw new AssertionError("accepted malformed width"); }
            catch(IllegalArgumentException expected) { /* rejected */ }
        }
        try { decode(null); throw new AssertionError("accepted null"); }
        catch(IllegalArgumentException expected) { /* rejected */ }
        System.out.println("AUTH_U64_STORAGE_PASS checks=52");
    }
}
