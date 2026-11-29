# Incremental namespace identity reconciliation

Recover the unique structured namespace digest and strict source-encoding
changes from Java PR #1887 on the current main snapshot. Do not replace the
newer compiler, pinned package layout or additional rollback tests.
Namespace display strings escape separator characters; internal aggregation
uses a structured (package identity, optional namespace) key. Version 2
digests use length-framed fields and exact SHA-256 member digests. Public
metadata digest values change intentionally; older metadata must not be
treated as current. These are interface metadata, not persisted checked
AST or native object-file authorization.

The prior PR remains open pending full disposition and review. The existing
self-test is recovered alongside three previously missing JUnit methods.
