package dev.oreslang.runtime;

import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import java.util.Objects;

/** Opt-in trusted-host adapter for the arena's physical allocation callbacks.
 * Does not replace the actor runtime's combined charge ledger.
 * Only ActorNativeArena may invoke returned refunds, after freeing backing
 * or establishing that native allocation never succeeded.
 */
final class PhysicalLedgerArenaBudget implements ActorNativeArena.Budget {
    private final PhysicalReservationLedgerV1 ledger;

    PhysicalLedgerArenaBudget(PhysicalReservationLedgerV1 ledger) {
        this.ledger = Objects.requireNonNull(ledger);
    }

    @Override public Runnable reserve(int bytes) {
        if (bytes <= 0) throw new IllegalArgumentException("positive native charge required");
        // Allocate callback before reserving: callback allocation failure cannot
        // strand a newly charged receipt.
        Refund refund = new Refund(ledger);
        var receipt = ledger.reserve(bytes);
        if (receipt == null) throw new IllegalStateException("physical reservation exhausted");
        refund.receipt = receipt;
        return refund;
    }

    private static final class Refund implements Runnable {
        private final PhysicalReservationLedgerV1 ledger;
        private PhysicalReservationLedgerV1.Receipt receipt;
        Refund(PhysicalReservationLedgerV1 ledger) { this.ledger = ledger; }
        @Override public synchronized void run() {
            if (receipt == null) return;
            // Retain receipt on failure. Successful acknowledgement is final.
            if (!ledger.acknowledgeReclaim(receipt))
                throw new IllegalStateException("physical reservation acknowledgement rejected");
            receipt = null;
        }
    }
}
