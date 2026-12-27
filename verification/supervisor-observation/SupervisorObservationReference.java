import java.util.UUID;

/** Host-only reference; not wired to a supervisor or durable ledger. */
public final class SupervisorObservationReference {
    enum State { PENDING, ACCEPTED, RUNNING, CONVERGED, FAILED }
    record Identity(UUID process, UUID boot, UUID receipt, UUID key) {
        boolean valid() {
            UUID nil = new UUID(0, 0);
            return !process.equals(nil) && !boot.equals(nil)
                && !receipt.equals(nil) && !key.equals(nil);
        }
    }
    static boolean admit(boolean authenticated, Identity expected, Identity actual,
                         State current, State report, long previous, long sequence) {
        if (!authenticated || !expected.valid() || !expected.equals(actual)
                || Long.compareUnsigned(sequence, previous) <= 0) return false;
        return switch (current) {
            case ACCEPTED -> report == State.RUNNING || report == State.CONVERGED || report == State.FAILED;
            case RUNNING -> report == State.CONVERGED || report == State.FAILED;
            default -> false;
        };
    }
    public static void main(String[] args) {
        UUID a = new UUID(0, 1), b = new UUID(0, 2), c = new UUID(0, 3), d = new UUID(0, 4);
        UUID foreign = new UUID(0, 5);
        Identity expected = new Identity(a, b, c, d);
        Identity[] variants = {expected, new Identity(foreign,b,c,d), new Identity(a,foreign,c,d),
            new Identity(a,b,foreign,d), new Identity(a,b,c,foreign)};
        long[] sequences = {0, 1, 2, Long.MAX_VALUE, Long.MIN_VALUE, -1L};
        int cases = 0, allowed = 0;
        for (State current : State.values()) for (State report : State.values())
            for (boolean auth : new boolean[]{false,true}) for (int v = 0; v < variants.length; v++)
                for (int i = 0; i < sequences.length; i++) for (int j = 0; j < sequences.length; j++) {
                    boolean edge = (current == State.ACCEPTED && report.ordinal() >= 2)
                        || (current == State.RUNNING && report.ordinal() >= 3);
                    boolean want = auth && v == 0 && j > i && edge;
                    boolean got = admit(auth, expected, variants[v], current, report, sequences[i], sequences[j]);
                    if (got != want) throw new AssertionError("admission mismatch");
                    cases++;
                    if (got) allowed++;
                }
        Identity nil = new Identity(new UUID(0,0),b,c,d);
        if (admit(true,nil,nil,State.ACCEPTED,State.CONVERGED,0,1)) throw new AssertionError("nil admitted");
        System.out.printf("Java host reference: %d cases, %d admitted; nil control passed%n", cases, allowed);
    }
}
