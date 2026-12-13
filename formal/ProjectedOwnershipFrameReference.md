# Projected ownership reference gate (issue #134)

This is a deliberately bounded abstract model, not a claim that path-aware
moves are implemented. It uses two disjoint slots, root-level shared/exclusive
loans and a single atomic transition. Read-only access preserves ownership;
an owned move invalidates exactly one occupied slot; replacement restores it.
A rejection leaves all state unchanged. Four independently checked faulty
transitions serve as mutation witnesses.

Production implementation must distinguish read, copy, borrow, move and replace
in checked IR; carry canonical root/path identity; prove exact invalidation
and disjointness; preserve provenance across joins; reject unresolved dynamic
aliases; and separately prove suspension, cancellation, destructor/cleanup,
actor and channel boundaries. This finite model excludes those concerns,
does not model allocated identities or destructors, and does not authorize
changes to existing conservative diagnostics.

Run `node formal/ProjectedOwnershipFrameReference.mjs`.
