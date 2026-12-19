// HOST_ONLY projection of the existing LLVM scalar logical-slot framing.
// Inputs are fixed synthetic metadata, not authenticated interface receipts.
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

public final class ScalarSlotReference {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static List<String> fields(String module) {
        return List.of("atto-scalar-logical-slot-v1", "fixture/app", module,
            "atto-llvm-1", "llvm-aot-v1", "ownership-strict-v1", "i64()", module, module, "value");
    }
    static byte[] frame(List<String> fields) throws IOException {
        if (fields.size()!=10) throw new IllegalArgumentException("arity");
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)) {
            for(String field:fields) {
                if(field.isEmpty() || field.length()>256 || !field.chars().allMatch(c -> c>=32 && c<=126))
                    throw new IllegalArgumentException("fixture field");
                byte[] b=field.getBytes(StandardCharsets.US_ASCII);
                out.writeInt(b.length);out.write(b);
            }
        }
        return bytes.toByteArray();
    }
    static String symbol(List<String> fields) throws Exception {
        return "__atto_slot_v1_"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frame(fields)));
    }
    public static void main(String[] args) throws Exception {
        var cart=fields("cart");var tax=fields("tax");
        var c=symbol(cart);var t=symbol(tax);
        check(c.equals("__atto_slot_v1_acf120c1f9e3bb1ee4ac565e97c51d34eea32ea905951e2c7299fd6fc3bd00e3"));
        check(t.equals("__atto_slot_v1_7c3009d34ac307a6c621145bdb2fe8df4215e18e8b735611c1357ceb18e40b72"));
        check(frame(cart).length==141 && frame(tax).length==138);
        // Vary each framed field, even those fixed by the real v1 profile.
        for(int i=0;i<10;i++) {
            var changed=new java.util.ArrayList<>(cart);changed.set(i,changed.get(i)+"x");
            check(!symbol(changed).equals(c));
        }
        var left=new java.util.ArrayList<>(cart);var right=new java.util.ArrayList<>(cart);
        left.set(1,"a");left.set(2,"bc");right.set(1,"ab");right.set(2,"c");
        check(!symbol(left).equals(symbol(right)));
        for(String invalid:List.of("", "a".repeat(257), "\u00e9")) {
            var changed=new java.util.ArrayList<>(cart);changed.set(1,invalid);
            try { frame(changed);throw new AssertionError("accepted invalid field"); }
            catch(IllegalArgumentException expected) { /* expected */ }
        }
        System.out.println("cart="+c);System.out.println("tax="+t);
        System.out.println("SCALAR_SLOT_REFERENCE_PASS golden=2 field_changes=10 ambiguous_concat=1 malformed=3");
    }
}
