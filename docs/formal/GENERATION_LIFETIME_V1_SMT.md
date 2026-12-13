# Full-width generation identity model

The QF_BV model checks positive signed-64-bit counters, an explicit upper bound, non-wrapping successful activation and denial-state stability. It separates ledger identity from numeric generations and requires a loan's stored owner generation to match a live owner. Twelve UNSAT obligations and six SAT controls are checked in exact order.

Scope: arithmetic and identity predicates only. Ledger domain identifiers are abstract, immutable and non-reused by assumption. The Java host uses opaque object identity; native handle encoding and concurrent publication are not established by this model. The model does not prove compiler/source correspondence, arbitrary writes, reborrowing, actual memory reclamation or allocator safety. Implementation correspondence is bounded separately by the generation ledger oracle. No production runtime authority. Solver execution pending.
