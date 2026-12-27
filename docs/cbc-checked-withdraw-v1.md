# CBC checked withdrawal — backend integration checkpoint
Draft only. Canonical proposal: https://github.com/atto-lang/atto-spec/pull/631 (proposals/cbc-checked-withdraw-v1.md); conformance https://github.com/atto-lang/atto-platform-conformance/pull/1826. Local reference tests are not this backend's evidence.

## Pinned shared inputs
- withdraw-ok.atto: 7edd8a2e7a5de999e3e5d6985dfc5eb35c0eb795 (return 42)
- withdraw-pre-fail.atto: 085859e464713cafef4cc4f43c956ca17c0a135c (requires failure)
- withdraw-post-fail.atto: 8b66652aacacbd91e584daf73c42baa0f96e40e6 (ensures failure)
All live under fixtures/cbc-checked-withdraw-v1 in the conformance draft; verify exact bytes when importing through authorized repository mechanisms. Syntax candidate follows Rust #516; comparison-only guards do not prove the stronger arithmetic postcondition.

## Formal reference inputs
Mathematical QF_LIA: 4ef62ebdf9cd390413be7118f6f13b8996864882 (7 expected solver outcomes). Machine QF_BV: e8c239e4d24a2833c228911254ca22e9c3ac78af (5 expected outcomes, including no signed wraparound and nonnegative result). Both locally executed with Z3 4.13.3; neither is verification of generated code. Node bounded model: 59e3f184f6ee97885b1621e5be001fdb53d280f7, 65,536 pairs and three mutation controls. No independently checked certificates yet.

## Admission
Keep comparison-only runtime guard profile separate from strict static verification. The latter requires a typed VC, nonvacuity, caller obligation, return obligation, machine range proof, and lowering check. UNKNOWN cannot authorize strict verified artifacts. Do not change existing error/cleanup guarantees or treat parse rejection as runtime guard evidence. No old snapshots in v1 (#211 explicitly defers). All backend tests NOT_EXECUTED.

## Integration disposition
Reviewed the #792 status and RefinementRules.java patch: its closed interval host substrate handles int/string, bounded clauses, checked scalar admission and immutable descriptors; full guest admission is explicitly gated. Reuse its interval representation and purity/checked-construction decisions, rather than introducing a competing refinement evaluator. Reconcile with spec #211 result binder; implement caller and body range obligations at TypeChecker and checked normal-return instrumentation in the production compiler. Preserve value identity and cleanup. Do not enable type admission solely because Interval.entails returns true. Independently test JVM and Graal native AOT guest paths with the pinned corpus and an intentionally mutated lowering. No modifications to #792 or existing compiler code in this draft checkpoint.
