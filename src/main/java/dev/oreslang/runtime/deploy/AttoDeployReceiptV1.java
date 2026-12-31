package dev.oreslang.runtime.deploy;

/**
 * Java host port of the portable operation receipt rules, atto-common-source
 * {@code stdlib/core/deploy_receipt.atto}: whether a deployment request
 * submitted under an ID runs, returns its first receipt, or is refused.
 * {@code receipt-vectors-v1.txt} is normative and vendored under
 * {@code src/test/resources/atto-hot-deploy-v1}.
 */
public final class AttoDeployReceiptV1 {
    private AttoDeployReceiptV1() { }

    /** Run it, record the outcome, set {@code high} to its sequence. */
    public static final int RUN = 0;
    /** Return the recorded receipt, change nothing. */
    public static final int REPLAY = 1;
    /** This ID already belongs to a different request. */
    public static final int CONFLICT = 2;
    /** It ran and was evicted, or a later ID ran first. Never run it now. */
    public static final int EXPIRED = 3;
    /** Another instance's ID: its outcome is not known here. */
    public static final int UNKNOWN = 4;
    /** Never issued. */
    public static final int INVALID = 5;

    /**
     * {@code receipt_admit}.
     *
     * @param issued      last sequence number issued
     * @param high        highest sequence number run so far
     * @param retained    the table still holds this ID's receipt
     * @param sameRequest that receipt is for exactly this request
     */
    public static int admit(boolean sameNamespace, long sequence, long issued, long high,
                            boolean retained, boolean sameRequest) {
        if (!sameNamespace) return UNKNOWN;
        if (sequence < 1 || sequence > issued) return INVALID;
        if (retained) return sameRequest ? REPLAY : CONFLICT;
        return sequence <= high ? EXPIRED : RUN;
    }

    /** {@code receipt_issue}: the next sequence number, or 0 when they run out. Never wraps. */
    public static long issue(long issued) {
        return issued < 0 || issued == Long.MAX_VALUE ? 0 : issued + 1;
    }

    /** {@code receipt_slot}: table slot for a sequence number, or -1 for bad input. */
    public static long slot(long sequence, long capacity) {
        return sequence < 1 || capacity < 1 ? -1 : sequence % capacity;
    }
}
