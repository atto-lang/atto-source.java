# Closed projected ownership reachability reference

Three disjoint slots, two bounded shared loans and one exclusive root loan; initial state all slots occupied and no loans. Breadth-first closure compares each transition with a separate occupancy-vector oracle. A denied operation retains state exactly. Ordinary-owner reads require occupied slot and no exclusive loan; fill is limited to empty slots to avoid pretending to model destruction. Six mutants cover overlapping loans, exclusive/empty reads, moves during a loan, retained moved slots and sibling invalidation. The bound and conservative ordinary-owner read policy are model assumptions, not proposed production semantics. No path depth, dynamic aliasing, identity, destructor, cancellation or implementation refinement claim.

Run `node formal/ProjectedOwnershipReachabilityReference.mjs`.
