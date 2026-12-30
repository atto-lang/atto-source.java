# Actor transfer and effects

Tracks #3900. Proposed implementation contract, NOT_EXECUTED.

Transfer commits only on successful mailbox admission; failure retains or returns ownership. Reject reachable mutable aliases and escaping actor-local captures. Compute effect sets to fixed point across recursive call graph; unknown calls require declared upper bound; subtract only lexically handled operations. Revalidate state across suspension.

Coordinate https://github.com/atto-lang/atto-spec/pull/883, https://github.com/atto-lang/atto-spec/pull/885 and https://github.com/atto-lang/atto-spec/pull/886 plus earlier #866–869 in atto-spec. Audit existing implementation before changing it. Require executable positive/negative tests and exact-head receipts. No implementation claim.
