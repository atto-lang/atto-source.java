# Shutdown shared accounting: phase refinement target

The existing five-category ledger induction covers serialized open-ledger reserve/refund. This separate model describes the intended shared aggregate accounting boundary when runtime admission is sealed.

Phase 0 admits atomic budget-checked reserve/refund; phase 1 retains the aggregate, including after a failed retirement wait; phase 2 denotes reaching the physical accounting-clear point after actor retirement, carrier exit and the drain/cleanup stage. Phase 2 does not mean that every cleanup hook succeeded or that close returned normally.

Correspondence targets: ActorRuntime.sealShutdownAdmission, reserveSharedRuntimeBytes, releaseSharedRuntimeBytes, and close. The implementation has asynchronous activity and can have pre-admitted operations in flight. The model assumes an atomic admission/refund boundary, treats the retirement and drain conditions as inputs, and does not establish that those conditions hold in the implementation. In particular, reserveSharedRuntimeBytes checks closed before entering the budget monitor; do not infer that an already-started reservation cannot finish after seal. Cleanup exceptions, private accounting, concurrency, liveness and full implementation refinement remain outside scope.

Run from the repository root: `z3 formal/ActorShutdownSharedAccounting.smt2`. Expected nine UNSAT results followed by seven SAT results. The SAT cases establish feasible transitions and distinguish selected incorrect alternatives (refund after seal, clear before carrier retirement, clear on wait failure). A solver pass is evidence for the abstract model only.

Backend adoption: reuse these abstract transitions as a shared contract where the backend implements retained shutdown charging. Each backend must independently show correspondence and execute runtime positive and negative tests. Do not mark backend parity from a model-only pass.
