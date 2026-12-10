/** Bounded reference: accounting and close failure, not physical memory release. */
public final class MemoryReleaseModel {
    static String trace(int local, int aggregate, int fail) {
        boolean closed = false, confirmed = false, sticky = false;
        StringBuilder out = new StringBuilder();
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!confirmed && !sticky) {
                closed = true;
                if (fail != 0 || local > aggregate) sticky = true;
                else { aggregate -= local; local = 0; confirmed = true; }
            }
            if (!closed || confirmed == sticky || (confirmed && local != 0)) throw new AssertionError();
            out.append(local).append(',').append(aggregate).append(',').append(confirmed ? 1 : 0).append(',').append(sticky ? 1 : 0).append(';');
        }
        return out.toString();
    }
    public static void main(String[] args) {
        for (int local = 0; local <= 64; local++)
            for (int aggregate = 0; aggregate <= 64; aggregate++)
                for (int fail = 0; fail <= 1; fail++)
                    System.out.println(trace(local, aggregate, fail));
    }
}
