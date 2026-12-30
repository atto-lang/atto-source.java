import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Independent host reference, not compiler or guest execution. */
public final class ZordeStringPolicyReference {
    record Schema(int min, int max, int policy) {
        boolean entails(Schema q) {
            return min >= q.min && max <= q.max && (q.policy == 0 || policy == q.policy
                || (q.policy == 1 && (policy == 2 || policy == 3)));
        }
    }
    static boolean scalar(String s, Schema q) {
        int n = 0;
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            if (cp >= 0xd800 && cp <= 0xdfff) return false;
            boolean upper = cp >= 65 && cp <= 90;
            boolean lower = cp >= 97 && cp <= 122;
            if (!(q.policy == 0 || q.policy == 1 && (upper || lower)
                || q.policy == 2 && upper || q.policy == 3 && lower)) return false;
            n++;
            i += Character.charCount(cp);
        }
        return n >= q.min && n <= q.max;
    }
    static boolean utf8(String s, Schema q) {
        final ByteBuffer bytes;
        try {
            bytes = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(s));
        } catch (CharacterCodingException e) { return false; }
        int n = 0;
        while (bytes.hasRemaining()) {
            int b = bytes.get() & 255;
            if ((b & 192) != 128) n++;
            boolean upper = b >= 65 && b <= 90;
            boolean lower = b >= 97 && b <= 122;
            if (!(q.policy == 0 || q.policy == 1 && (upper || lower)
                || q.policy == 2 && upper || q.policy == 3 && lower)) return false;
        }
        return n >= q.min && n <= q.max;
    }
    static void strings(List<String> out, String prefix, int left) {
        out.add(prefix);
        if (left == 0) return;
        for (String x : List.of("A", "Z", "a", "z", "0", "\u00e9", "\ud83d\ude00"))
            strings(out, prefix + x, left - 1);
    }
    static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        var inputs = new ArrayList<String>();
        strings(inputs, "", 4);
        inputs.addAll(List.of("\ud800", "\udc00", "A\ud800", "\udc00a", "\ud800\ud800"));
        var schemas = new ArrayList<Schema>();
        for (int a=0; a<=4; a++) for (int b=a; b<=4; b++)
            for (int p=0; p<4; p++) schemas.add(new Schema(a,b,p));
        long compared=0, implications=0, positive=0, malformed=0;
        for (String s : inputs) {
            boolean[] accepted = new boolean[schemas.size()];
            for (int i=0;i<schemas.size();i++) {
                var q=schemas.get(i);
                accepted[i]=scalar(s,q);
                require(accepted[i] == utf8(s,q));
                if (accepted[i]) positive++;
                compared++;
                if (s.codePoints().anyMatch(cp -> cp>=0xd800 && cp<=0xdfff)) {
                    require(!accepted[i]); malformed++;
                }
            }
            for (int i=0;i<schemas.size();i++) if (accepted[i])
                for (int j=0;j<schemas.size();j++) if (schemas.get(i).entails(schemas.get(j))) {
                    require(accepted[j]); implications++;
                }
        }
        require(scalar("",new Schema(0,0,3)));
        require(scalar("\ud83d\ude00",new Schema(1,1,0)));
        require(!scalar("\u00e9",new Schema(1,1,1)));
        require(!scalar("a",new Schema(1,1,2)));
        require(!scalar("A",new Schema(1,1,3)));
        require(!new Schema(0,0,0).entails(new Schema(0,0,3)));
        System.out.printf("ZORDE_POLICY_REFERENCE_PASS inputs=%d schemas=%d comparisons=%d implications=%d accepted=%d malformed=%d controls=6%n",
            inputs.size(),schemas.size(),compared,implications,positive,malformed);
    }
}
