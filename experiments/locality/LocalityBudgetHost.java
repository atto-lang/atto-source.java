// Standalone host reference: serialized queue selection, not execution authority.
public final class LocalityBudgetHost {
    private static final int LIMIT = 3;
    private static final int NONE = -1;
    private static final int MISSING = -2;
    private int bypass;
    private final long[] counts = new long[4];
    private int preview(int len, int preferred) {
        if (len == 0) return -1;
        if (preferred < 0 || preferred >= len || bypass == LIMIT) return 0;
        return preferred;
    }
    private int dispatch(int len, int preferred, boolean authorized) {
        int pos = preview(len, preferred);
        if (pos < 0) { bypass = 0; return -1; }
        if (!authorized) return -1;
        int kind = preferred == NONE ? 0 : preferred < 0 || preferred >= len ? 2 : pos != preferred ? 3 : 1;
        if (counts[kind] != -1L) counts[kind]++; // unsigned u64 saturation
        bypass = pos == 0 ? 0 : bypass + 1;
        return pos;
    }
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("locality invariant");
    }
    public static void main(String[] args) {
        long cases = 0, checks = 0;
        LocalityBudgetHost b = new LocalityBudgetHost();
        for (int len = 0; len <= 512; len++) {
            for (int age = 0; age <= LIMIT; age++) {
                for (int pref = MISSING; pref <= len + 1; pref++) {
                    for (boolean allow : new boolean[]{false, true}) {
                        b.bypass = age;
                        java.util.Arrays.fill(b.counts, -2L);
                        b.counts[2] = -1L;
                        long[] old = b.counts.clone();
                        int want = len == 0 ? -1 : age < LIMIT && pref >= 0 && pref < len ? pref : 0;
                        int result = b.dispatch(len, pref, allow);
                        require(result == (allow ? want : -1));
                        require(b.bypass == (len == 0 ? 0 : !allow ? age : want == 0 ? 0 : age + 1));
                        require(b.bypass <= LIMIT);
                        int kind = pref == NONE ? 0 : pref < 0 || pref >= len ? 2 : pref != want ? 3 : 1;
                        for (int k = 0; k < 4; k++) {
                            long expected = allow && len != 0 && k == kind && old[k] != -1L ? old[k] + 1 : old[k];
                            require(b.counts[k] == expected);
                        }
                        cases++; checks += 7;
                    }
                }
            }
        }
        System.out.println("JAVA_LOCALITY_HOST_PASS cases=" + cases + " checks=" + checks);
    }
}
