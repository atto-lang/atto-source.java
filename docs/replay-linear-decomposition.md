# Replay window: linear remainder decomposition

This is a reference arithmetic proof, not a proof of compiler lowering or production array behavior.

For positive capacity c, Euclidean division gives n = q*c + r, 0 <= r < c, with r = n mod c. Let z = r+d, 0 <= d <= 2*c, and define k = 0, 1 or 2 according to whether z < c, c <= z < 2*c, or 2*c <= z. Define f = z - k*c. The SMT model treats r as an arbitrary legal remainder, a stronger assumption than fixing any particular n. It proves 0 <= f < c, bounded k and z, reconstruction z = k*c + f, uniqueness among legal relative decompositions, and intermediate signed-32-bit bounds. Carry is explicitly piecewise linear; no symbolic multiplication or modulo query is needed.

Substitution into n+d gives n+d = (q+k)*c + f. Since c > 0 and 0 <= f < c, uniqueness in the Euclidean division theorem gives f = (n+d) mod c. That final inference is a mathematical deduction, not an additional solver query. For the nonnegative domain, truncating signed remainder agrees with mathematical modulo. Two SAT controls establish a reachable maximum-capacity boundary and a range violation when the second subtraction is omitted.

This supplements, rather than disables or replaces, the existing absolute modulo SMT proof. The original proof's hosted UNKNOWN remains a failed qualification, not UNSAT. The model says nothing about runtime synchronization, actual array indices, guest execution, or backend equivalence.
