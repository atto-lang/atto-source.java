// HOST_ONLY independent Java reference for atto-spec#718. Not compiler admission.
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

public final class ScalarInterfaceCodecV1 {
    private static final byte[] MAGIC = "ATTOABI1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DOMAIN = "atto.scalar-interface.host.v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final HexFormat HEX = HexFormat.of();
    private record Signature(String name, int[] params, int result) {}
    private static boolean letter(int b) { return b >= 'A' && b <= 'Z' || b >= 'a' && b <= 'z' || b == '_'; }
    private static boolean nameByte(int b, int index) { return letter(b) || index > 0 && b >= '0' && b <= '9'; }
    private static void valid(boolean ok) { if (!ok) throw new IllegalArgumentException("invalid scalar interface"); }
    private static void check(boolean ok) { if (!ok) throw new AssertionError("test failed"); }
    private static byte[] encode(Signature s) {
        int n = s.name.length(), k = s.params.length;
        valid(n >= 1 && n <= 64 && k <= 2 && s.result >= 0 && s.result <= 3);
        byte[] b = Arrays.copyOf(MAGIC, 13 + n + k);
        b[8] = 1; b[9] = 1; b[10] = (byte)n;
        for (int i = 0; i < n; i++) { int ch = s.name.charAt(i); valid(nameByte(ch,i)); b[11+i] = (byte)ch; }
        b[11+n] = (byte)k;
        for (int i = 0; i < k; i++) { int t = s.params[i]; valid(t >= 1 && t <= 3); b[12+n+i] = (byte)t; }
        b[b.length-1] = (byte)s.result;
        return b;
    }
    private static Signature decode(byte[] b) {
        valid(b.length >= 14 && b.length <= 79);
        for (int i = 0; i < MAGIC.length; i++) valid(b[i] == MAGIC[i]);
        valid(b[8] == 1 && b[9] == 1);
        int n = Byte.toUnsignedInt(b[10]);
        valid(n >= 1 && n <= 64 && 13+n <= b.length);
        for (int i = 0; i < n; i++) valid(nameByte(Byte.toUnsignedInt(b[11+i]),i));
        int k = Byte.toUnsignedInt(b[11+n]);
        valid(k <= 2 && b.length == 13+n+k);
        int[] p = new int[k];
        for (int i = 0; i < k; i++) { p[i] = Byte.toUnsignedInt(b[12+n+i]); valid(p[i] >= 1 && p[i] <= 3); }
        int r = Byte.toUnsignedInt(b[b.length-1]); valid(r <= 3);
        return new Signature(new String(b, 11, n, StandardCharsets.US_ASCII),p,r);
    }
    private static byte[] fingerprint(byte[] b) throws Exception {
        decode(b);
        MessageDigest hash = MessageDigest.getInstance("SHA-256"); hash.update(DOMAIN); return hash.digest(b);
    }
    private static boolean accepted(byte[] b) {
        Signature s;
        try { s = decode(b); } catch (IllegalArgumentException e) { return false; }
        check(Arrays.equals(b,encode(s))); return true;
    }
    private static void frameBoundaries() {
        int roundtrips=0, prefixes=0, suffixes=0, headers=0;
        for (int n=1;n<=64;n++) {
            String name="x".repeat(n);
            for(int a=0;a<=3;a++) for(int c=0;c<=3;c++) {
                if(a==0 && c!=0) continue;
                int[] p=a==0?new int[0]:c==0?new int[]{a}:new int[]{a,c};
                for(int r=0;r<=3;r++) {
                    byte[] b=encode(new Signature(name,p,r));
                    check(b.length==13+n+p.length && accepted(b));roundtrips++;
                    for(int len=0;len<b.length;len++){check(!accepted(Arrays.copyOf(b,len)));prefixes++;}
                    check(!accepted(Arrays.copyOf(b,b.length+1)));suffixes++;
                }
            }
            for(int k=0;k<=2;k++){
                int[] p=new int[k];Arrays.fill(p,1);
                byte[] b=encode(new Signature(name,p,2));
                for(int offset:new int[]{10,11+n}) for(int v=0;v<256;v++){
                    if(v==Byte.toUnsignedInt(b[offset]))continue;
                    byte[] changed=b.clone();changed[offset]=(byte)v;
                    check(!accepted(changed));headers++;
                }
            }
        }
        check(roundtrips==3328 && prefixes==156800 && suffixes==3328 && headers==97920);
        System.out.printf("SCALAR_FRAME_BOUNDARIES_PASS roundtrips=%d prefixes=%d suffixes=%d headers=%d%n",roundtrips,prefixes,suffixes,headers);
        byte[] b=encode(new Signature("x".repeat(64),new int[]{1,2},3));
        int cases=0,valid=0;
        for(int i=0;i<64;i++)for(int v=0;v<256;v++){
            byte[] changed=b.clone();changed[11+i]=(byte)v;
            boolean expected="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz_".indexOf(v)>=0 ||
                (i>0 && "0123456789".indexOf(v)>=0);
            check(accepted(changed)==expected);
            if(expected){check(decode(changed).name.charAt(i)==v);valid++;}
            cases++;
        }
        check(cases==16384 && valid==4022);
        System.out.printf("SCALAR_NAME_ALPHABET_PASS cases=%d accepted=%d rejected=%d%n",cases,valid,cases-valid);
    }
    public static void main(String[] args) throws Exception {
        frameBoundaries();
        byte[] golden = encode(new Signature("f",new int[]{1,2},3));
        check(HEX.formatHex(golden).equals("4154544f414249310101016602010203"));
        check(HEX.formatHex(fingerprint(golden)).equals("577a7c9f5756166a5093d149875506485450d80e14fa539e8d386fd370343cb5"));
        MessageDigest vectors = MessageDigest.getInstance("SHA-256");
        MessageDigest outcomes = MessageDigest.getInstance("SHA-256");
        int cases=0, mutations=0, validMutations=0, truncations=0, suffixes=0;
        for (int a=0;a<=3;a++) for(int c=0;c<=3;c++) {
            if(a==0 && c!=0) continue;
            int[] params = a==0?new int[0]:c==0?new int[]{a}:new int[]{a,c};
            for(int r=0;r<=3;r++) {
                byte[] b=encode(new Signature("atto_scalar_probe",params,r));
                check(accepted(b)); vectors.update(b); vectors.update(fingerprint(b)); cases++;
                for(int n=0;n<b.length;n++) {check(!accepted(Arrays.copyOf(b,n)));truncations++;}
                for(int n=0;n<256;n++) {byte[] tail=Arrays.copyOf(b,b.length+1);tail[b.length]=(byte)n;check(!accepted(tail));suffixes++;}
                for(int i=0;i<b.length;i++) for(int n=0;n<256;n++) {
                    byte[] changed=b.clone();changed[i]=(byte)n;boolean ok=accepted(changed);
                    outcomes.update((byte)(ok?1:0));mutations++;if(ok)validMutations++;
                }
            }
        }
        check(cases==52);
        check(accepted(encode(new Signature("x".repeat(64),new int[]{1,3},2))));
        System.out.printf("HOST_ONLY signatures=%d mutations=%d accepted=%d truncations=%d suffixes=%d%n",cases,mutations,validMutations,truncations,suffixes);
        String vectorDigest = HEX.formatHex(vectors.digest()), outcomeDigest = HEX.formatHex(outcomes.digest());
        check(vectorDigest.equals("629d1fb38f24e71a760a6960b7b91362772616e68c6fee257b168e8b6e980329"));
        check(outcomeDigest.equals("01428de1dd0491bd8dee5c1a63187c8d0a58ac1ef9917077139bebf2e603796a"));
        System.out.println("vectors="+vectorDigest);
        System.out.println("outcomes="+outcomeDigest);
    }
}
