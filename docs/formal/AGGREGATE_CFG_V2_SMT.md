# V2 local transition invariant proof

This is a bit-vector SMT model of the single-owner projection of the Java V2 event transitions. It quantifies implicitly over all 16-bit loan masks, descriptor masks and one-hot event slots by searching for counterexamples. The local invariant states that held loans belong to this owner, inactive owners have no held loan, and if an exclusive loan is held it is the sole held loan. Create, borrow, release and retire preserve this invariant; reads and suspension have explicit preconditions. Eight satisfiable controls test non-vacuity.

Composition assumptions: each loan descriptor has exactly one immutable owner, owner-local masks are disjoint, and global suspension checks all active loans. NOP and other-owner operations preserve the local state. This establishes a model-level induction argument for every finite prefix, conditional on complete valid event inventory. It is not a mechanized correspondence proof for the Java code, a proof of source extraction, runtime generation identity, stale handles, writes, or nested reborrowing. The existing differential Java harness provides a separate bounded implementation check.

The gate requires ordered O1..O14 UNSAT and C1..C8 SAT; unknown, missing, reordered or extra outputs fail. Solver execution pending.
