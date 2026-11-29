# Local scalar const v2 index admission

Scope: repair the typed scalar local runtime-initializer rejection exposed by actual three-backend CI run 46292603104. See atto-spec spec/27-implicit-const-and-const-mut.md, commit 12757402b013b91e35a296f8a62fc8b03d1aff34, November 27 local-bindings v2 amendment, which explicitly supersedes v1 local const admission. Do not treat old v1 negative fixtures as the v2 oracle.

This narrow migration retains the real type checker, existing binding kind and immutability, and optional compile-time folding metadata. It removes only the null-fold rejection of checked typed scalar locals. Existing overflow and evaluation-budget diagnostics, const-mut migration, aggregate const, shadowing and file/module/class constants are deliberately not generalized by this PR. Full v2 language and guest parity remain outstanding.

Tests include original live failing index fixture, runtime calls in explicit/implicit local const, incompatible type and immutable replacement rejection, and historical runtime-init fixture guest execution (expected exit 42). No fixture source rewritten. Pending actual Java test and differential execution.
