# Checked affine plan to aggregate lifetime CFG (restricted audit)

This opt-in source facade runs the existing strict parser, type checker, ownership checker, affine drop elaborator and structural verifier before the CFG audit. It accepts only the existing affine plan subset. Each parameter is a logical token; a local transfer changes its slot but not its identity. Return publication maps to an abstract ESCAPE event, not a physical actor-heap placement. The storage plan is deliberately discarded. Each branch is unfolded with an independent token-to-slot map; malformed or oversized plans are rejected.

Invariant: at each projected instruction, the live token map is a bijection between the live affine slots and the active CFG owner identities. CREATE introduces each input once; local transfer preserves the token; DROP/return publication removes exactly that token. A branch copies the map; Finish requires an empty map. By induction on this finite instruction tree, each accepted projected path conserves ownership tokens, subject to the correctness of the checked-source affine elaborator. The independent original verifier still checks LIFO, return element type, slot reuse, and return protocol; the CFG audit does not replace it.

Limits: at most eight initial owners and 256 projected vertices; no cyclic source lowering, borrowing, exception or suspension support, closure capture, physical stack assignment, native ABI, or zero-GC certification. Budget rejection is an opt-in audit limitation, not a rejection of otherwise valid general Atto programs. No new production authority.

Evidence: new JUnit suite covers actual strict-source facade, local transfer, branch-specific returns, shared subtrees, owner/vertex limits and malformed plans. Hosted exact-tree execution pending.
