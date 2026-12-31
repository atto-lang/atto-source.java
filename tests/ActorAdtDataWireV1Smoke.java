import dev.oreslang.runtime.ActorAdtDataWireV1;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;

/** Standalone exact-byte Java runtime DATA profile test; no GraalVM dependencies. */
public final class ActorAdtDataWireV1Smoke {
    static void check(boolean valid, String why) {
        if (!valid) throw new AssertionError(why);
    }
    static byte[] hex(String value) { return HexFormat.of().parseHex(value); }
    static void roundTrip(ActorAdtDataWireV1.Value value, String expected) {
        var wire = ActorAdtDataWireV1.encode(value);
        check(Arrays.equals(wire, hex(expected)), "wire drift: " + value);
        check(ActorAdtDataWireV1.decode(wire).equals(value), "ADT identity lost: " + value);
    }
    static void deny(byte[] bytes) {
        try {
            ActorAdtDataWireV1.decode(bytes);
            throw new AssertionError("malformed/in-band CONTROL bytes accepted");
        } catch (IllegalArgumentException expected) { }
    }
    public static void main(String[] args) {
        roundTrip(new ActorAdtDataWireV1.None(), "41544144010100");
        roundTrip(new ActorAdtDataWireV1.SomeOk(42), "415441440101012a00000000000000");
        roundTrip(new ActorAdtDataWireV1.SomeOk(-1), "41544144010101ffffffffffffffff");
        roundTrip(new ActorAdtDataWireV1.SomeOk(Long.MIN_VALUE), "415441440101010000000000000080");
        roundTrip(new ActorAdtDataWireV1.SomeErr(""), "415441440101020000");
        roundTrip(new ActorAdtDataWireV1.SomeErr("é"), "415441440101020200c3a9");
        var rng = new Random(20261116L);
        for (int i = 0; i < 256; ++i) {
            var value = new ActorAdtDataWireV1.SomeOk(rng.nextLong());
            check(ActorAdtDataWireV1.decode(ActorAdtDataWireV1.encode(value)).equals(value),
                    "random signed i64 payload drift");
        }
        for (int i = 0; i <= 256; i += 2) {
            var value = new ActorAdtDataWireV1.SomeErr("x".repeat(i));
            check(ActorAdtDataWireV1.decode(ActorAdtDataWireV1.encode(value)).equals(value),
                    "bounded Err length drift");
        }
        var good = hex("415441440101020200c3a9");
        for (int n = 0; n < good.length; ++n) deny(Arrays.copyOf(good, n));
        for (int idx = 0; idx < 7; ++idx) {
            var changed = good.clone();
            changed[idx] = (byte) (idx == 6 ? 127 : changed[idx] ^ 1);
            deny(changed);
        }
        deny(hex("41544144010100ff")); // extra None payload
        deny(hex("4154414401010100000000000000")); // truncated i64
        deny(hex("415441440101020300c3a9")); // false string length
        deny(hex("415441440101020200c328")); // invalid UTF-8
        var over = new byte[266];
        System.arraycopy(good, 0, over, 0, 7);
        deny(over);
        try {
            new ActorAdtDataWireV1.SomeErr("\uD800");
            throw new AssertionError("unpaired UTF-16 surrogate encoded");
        } catch (IllegalArgumentException expected) { }
        try {
            new ActorAdtDataWireV1.SomeErr("a".repeat(257));
            throw new AssertionError("unbounded Err payload encoded");
        } catch (IllegalArgumentException expected) { }
        // Independent two-byte UTF-8 oracle plus canonical re-encode.
        int accepted = 0;
        for (int a=0; a<256; a++) for (int b=0; b<256; b++) {
            byte[] wire = hex("4154414401010202000000");
            wire[9]=(byte)a; wire[10]=(byte)b;
            boolean valid=(a<128 && b<128)||(a>=194 && a<=223 && b>=128 && b<=191);
            if (valid) {
                check(Arrays.equals(ActorAdtDataWireV1.encode(ActorAdtDataWireV1.decode(wire)),wire),"UTF8 reencode"); accepted++;
            } else deny(wire);
        }
        check(accepted==18304,"UTF8 domain count");
        for (int n=0;n<65536;n++) {
            byte[] wire=hex("41544144010102010078");
            wire[7]=(byte)n; wire[8]=(byte)(n>>>8);
            if(n==1) check(ActorAdtDataWireV1.decode(wire).equals(new ActorAdtDataWireV1.SomeErr("x")),"length 1");
            else deny(wire);
        }
        for(int t=3;t<256;t++){byte[] wire=hex("41544144010100");wire[6]=(byte)t;deny(wire);}
        roundTrip(new ActorAdtDataWireV1.SomeErr("\uFEFF"),"415441440101020300efbbbf");
        System.out.println("ADT_DOMAIN_PASS|utf8=65536|accepted=18304|lengths=65536|tags=253");
        System.out.println("JAVA_ADT_DATA_WIRE_V1_PASS|profiles=6|control_authority=none|guest_execution=no");
    }
}
