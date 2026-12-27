// Standalone host reference only; no compiler, JSON parser, or database authority.
public final class VerifyCheckedCensusPin {
    private record Pin(String compiler, String source, String guest, String graph,
                       String generation, String unit, String profile, long function) {}
    private static boolean lowerHex(String s, int size) {
        return s != null && s.length() == size && s.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f');
    }
    private static boolean generation(String s) {
        if (s == null || s.isEmpty() || s.length() > 19 || s.length() > 1 && s.charAt(0) == '0'
                || !s.chars().allMatch(c -> c >= '0' && c <= '9')) return false;
        try { return Long.parseLong(s) >= 0; } catch (NumberFormatException e) { return false; }
    }
    private static boolean unit(String s) {
        if (s == null || s.isEmpty() || s.length() > 512) return false;
        for (String part : s.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || !part.chars().allMatch(c ->
                    c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c == '_' || c == '-' || c == '.')) return false;
        }
        return true;
    }
    private static boolean valid(Pin p) {
        return p != null && lowerHex(p.compiler(),40) && lowerHex(p.source(),64) && lowerHex(p.guest(),64)
                && lowerHex(p.graph(),64) && generation(p.generation()) && unit(p.unit())
                && ("STRICT".equals(p.profile()) || "COMPATIBILITY".equals(p.profile()))
                && p.function() >= 0 && p.function() <= 4294967295L;
    }
    private static boolean admit(Pin expected, Pin actual) { return valid(expected) && valid(actual) && expected.equals(actual); }
    private static void check(boolean b) { if (!b) throw new AssertionError("pin reference disagreement"); }
    private static boolean bit(int mask, int i) { return (mask & 1 << i) != 0; }
    public static void main(String[] args) {
        String[] values = {"0","1","9007199254740991","9007199254740992","9007199254740993","9223372036854775806","9223372036854775807"};
        int cases=0, accepted=0, rejected=0, malformed=0;
        for (String gen : values) {
            Pin p = new Pin("a".repeat(40),"b".repeat(64),"c".repeat(64),"d".repeat(64),gen,"src/main.atto","STRICT",4294967295L);
            check(valid(p));
            for (int mask=0; mask<256; mask++) {
                Pin q = new Pin(bit(mask,0)?"e".repeat(40):p.compiler(),bit(mask,1)?"e".repeat(64):p.source(),
                        bit(mask,2)?"e".repeat(64):p.guest(),bit(mask,3)?"e".repeat(64):p.graph(),
                        bit(mask,4)?(gen.equals("0")?"1":"0"):gen,bit(mask,5)?"other.atto":p.unit(),
                        bit(mask,6)?"COMPATIBILITY":p.profile(),bit(mask,7)?0:p.function());
                check(valid(q)); boolean ok=admit(p,q); check(ok==(mask==0)); cases++; if(ok)accepted++;else rejected++;
            }
        }
        for (String bad : new String[]{"", "00", "+1", "-0", " 1", "1 ", "1\n", "1\r", "1e0", "9223372036854775808", "18446744073709551615", "\u0661", "1\u2028"}) { check(!generation(bad)); malformed++; }
        for (String bad : new String[]{"", "/a", "a/", "a//b", "../a", "a/./b", "a\nb", "a\rb", "a\u2028b", "a\\b", "a\"b"}) { check(!unit(bad)); malformed++; }
        for(String bad:new String[]{"a".repeat(39)+"\n","a".repeat(40)+"\n","A".repeat(40),"a".repeat(39)+"\r"}) { check(!lowerHex(bad,40)); malformed++; }
        check(cases==1792&&accepted==7&&rejected==1785&&malformed==28);
        System.out.printf("cases=%d accepted=%d rejected=%d malformed=%d%n",cases,accepted,rejected,malformed);
    }
}
