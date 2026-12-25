# Shared actor authority: proposed historical reference versus current policy

This note scopes the two independent reference models. It does not change the Atto language or runtime contract.

* Historical #547, recovered in #2449: the proposed single-writer matrix reserves ambient synchronized shared mutation to the host and allows actor-local writes and explicitly authorized frozen reads. This is a proposal, not a production assertion.
* Current Java: `ActorCapabilityIsolationTest.sharedActorMayUseTransitiveSharedStateWhenParentPolicyAllowsIt` explicitly admits capability-authorized shared state. `SharedMutexPublicationTest` exercises runtime publication accounting. Current behavior is retained; do not enforce the proposed host-only rule by changing admission checks without a canonical spec decision.
* Current receive lease model already exists in main. The abstract budget model recovered from #2444 describes per-task accounting independently of carrier migration. Neither model establishes a refinement relation to the production runtime.
* Cross-backend acceptance must distinguish current approved synchronized shared capability semantics from a proposed single-writer-only policy, use actual positive and negative guest tests, and verify runtime ownership and native AOT separately. Do not infer zero-GC, arbitrary concurrency, or security enforcement from finite reference results.

No historical actor-runtime or compiler changes are imported. Related #539/#547/#548/#549/#552 remain unresolved as language-policy changes. #2463 overlaps the abstract budget reference; do not merge duplicate content independently.
