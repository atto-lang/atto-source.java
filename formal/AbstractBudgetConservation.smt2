; Abstract conserved-resource transition, independent of host or guest implementation.
; Natural-number accounting for an arbitrary fixed initial allowance.
(set-logic QF_LIA)
(declare-const limit Int)
(declare-const used Int)
(declare-const remaining Int)
(declare-const charge Int)
(assert (and (>= limit 0) (>= used 0) (>= remaining 0) (= (+ used remaining) limit)))
(assert (and (>= charge 0) (<= charge remaining)))
(define-fun nextUsed () Int (+ used charge))
(define-fun nextRemaining () Int (- remaining charge))
; Charge preserves the conserved sum.
(push)(assert (distinct (+ nextUsed nextRemaining) limit))(check-sat)(pop)
; Charge leaves a nonnegative remainder.
(push)(assert (< nextRemaining 0))(check-sat)(pop)
; Cumulative admitted work cannot exceed initial allowance.
(push)(assert (> nextUsed limit))(check-sat)(pop)
; Cumulative accounting is monotone.
(push)(assert (< nextUsed used))(check-sat)(pop)
; Zero charge preserves both quantities.
(push)(assert (and (= charge 0) (or (distinct nextUsed used) (distinct nextRemaining remaining))))(check-sat)(pop)
; An admissible full charge exhausts remaining allowance.
(push)(assert (and (= charge remaining) (or (distinct nextUsed limit) (distinct nextRemaining 0))))(check-sat)(pop)
; Feasible nontrivial positive charge.
(push)(assert (and (= limit 7) (= used 2) (= charge 3) (= nextUsed 5) (= nextRemaining 2)))(check-sat)(pop)
