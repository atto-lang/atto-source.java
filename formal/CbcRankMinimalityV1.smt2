; Local inductive obligations for longest-path ranks in a finite DAG.
; Graph topology, complete successor inventory and the maximizing witness
; are assumptions; this is not a refinement proof of the Java implementation.
(set-logic QF_LIA)
(declare-const canonical Int)
(declare-const other Int)
(declare-const childCanonical Int)
(declare-const childOther Int)
(assert (and (>= canonical 0) (>= other 0) (>= childCanonical 0) (>= childOther 0)))
; A terminal pending node has canonical rank zero, minimal among nonnegative ranks.
(push)
(assert (= canonical 0))
(assert (< other canonical))
(check-sat)
(pop)
; For a nonterminal node choose a successor witnessing the maximum.
; Inductive hypothesis: every valid child rank dominates the canonical child rank.
(push)
(assert (and (= canonical (+ childCanonical 1)) (>= childOther childCanonical) (> other childOther)))
(assert (< other canonical))
(check-sat)
(pop)
; Strict edge inequality and maximum recurrence imply a positive rank at a parent.
(push)
(assert (= canonical (+ childCanonical 1)))
(assert (<= canonical childCanonical))
(check-sat)
(pop)
; Mutant: permit equality with a child, producing an insufficient certificate.
(push)
(assert (and (= canonical (+ childCanonical 1)) (= childOther childCanonical) (= other childOther) (< other canonical)))
(check-sat)
(pop)
; Nonvacuity: a valid nonterminal certificate can attain the canonical rank.
(push)
(assert (and (= canonical (+ childCanonical 1)) (= childOther childCanonical) (= other canonical) (> other childOther)))
(check-sat)
(pop)
