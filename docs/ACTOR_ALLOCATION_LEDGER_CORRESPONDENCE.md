# Actor allocation ledger correspondence

Forward-ported from #2662 onto Java main e6f9d44360682332a9b03fb566e364fab18491d4; ledger blob unchanged from the historical sample. Production ledger Git blob 9b68d8c532fcfd87399ea8027c3039ad17db1292. Shared abstract requirements: atto-platform-conformance #910.

## Implementation mapping

ActorRuntime owns one ActorChargeLedger per cell. Its synchronized reserve and release implement weighted category and aggregate guards; the callback runs before the local counter mutation. ActorMemorySlice uses SLICE plus private-runtime accounting, native heap uses HEAP plus shared-runtime accounting, shared shard/snapshot uses SHARD, output uses OUTPUT, mailbox uses MAILBOX. Identity checks, ownership, lifecycle and exactly-once release depend on callers, not on the category/byte-count ledger interface. Buffered output can intentionally survive physical actor retirement until drained; a model that zeroes every category on retirement must not be applied to that retained output without a separate lifetime contract.

## Executed correspondence slice

OpenJDK 21.0.12.1, javac --release 21 -Xlint:all -Werror, exact production ledger and history harness blob 6bbc02deacdb24c8a14f5f6a2a2226104b5072de, actually executed locally:

HISTORY_PASS rounds=1200 events=4800 overlapPairs=7200 controls=1200 accepted=3857 rejected=943

The history checker explores serial orders consistent with recorded wrapper invocation/response times and compares outcomes and all final category counters against an independent addition-based oracle. Four threads are admitted together at a barrier inside the recorded invocation intervals; all six pairs per round therefore overlap at the wrapper level, not necessarily inside ledger methods. Acceptance counts vary with scheduling. An intentionally impossible final-state observation is rejected each round. Two production ledgers share a synthetic synchronized bounded global counter. This tests observed bounded wrapper histories, not all possible JVM histories or production ActorRuntime global counters. No receipt identity, ABA, native placement, runtime retirement, guest or AOT execution claimed.

## Outstanding

Actual ActorRuntime tests ActorAllocationModelCorrespondenceTest and ActorUpgradeBudgetCorrespondenceTest, real runtime global accounting and lock-order audit, receipt provenance and retirement/retained-output lifetime refinement, and backend parity remain separate admission gates. No private mirror or source export authorized. Exact new-tree hosted CI pending.
