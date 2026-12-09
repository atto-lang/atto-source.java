# Historical opaque transport lease model

Stacked on Java PR #501 (historical JNI socket capability work). This is a backend-neutral abstract contract, not a proposal to restore the old networking subsystem or merge the historical tree into main.

The model assumes an atomic admission/transition, a trusted completion for an already admitted operation, authenticated owner and epoch, and at most two outstanding operations. The generation bound is signed i64 maximum; exhaustion denies transfer and reissue. The model does not cover physical kernel behavior, actual I/O, actor scheduling, multi-resource interactions, or Java memory ordering. The bound on outstanding operations is illustrative, not a required production limit.

Local replay: Z3 4.13.3.0, nine UNSAT obligations and five SAT controls (four nonvacuity checks and a drain-condition witness). Model Git blob 6f1d15a3f54e37b7969b6c694862c33c7c0e5384.

Run `z3 -smt2 formal/atto-socket-lease-refinement.smt2`; require exactly nine unsat lines followed by five sat lines, no errors or unknowns.

Current-main successor: Java's backend-owned stdlib/net/tcp_policy.atto specifies scalar admission only. A separate current-main implementation audit must bind this abstract lease contract to the actual runtime without restoring obsolete JNI sources. Use the same contract as a reference across native, JVM and Wasm transports only where the feature exists. No production guest or native qualification claimed.
