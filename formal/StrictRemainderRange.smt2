; Positive-divisor signed i64 remainder normalization reference.
; r is an abstract truncating remainder, not an implementation refinement.
; Zero and negative divisors, overflow traps, and intrinsic resolution are out of scope.
(set-logic QF_LIA)
(declare-const a Int)
(declare-const d Int)
(declare-const r Int)
(define-fun lo () Int (- 9223372036854775808))
(define-fun hi () Int 9223372036854775807)
(assert (and (<= lo a) (<= a hi) (<= 1 d) (<= d hi)))
(assert (and (< (- d) r) (< r d) (=> (>= a 0) (>= r 0)) (=> (<= a 0) (<= r 0))))
(define-fun m () Int (ite (< r 0) (+ r d) r))
; Signed remainder remains representable.
(push)(assert (or (< r lo) (> r hi)))(check-sat)(pop)
; Normalized remainder is in [0,d).
(push)(assert (or (< m 0) (>= m d)))(check-sat)(pop)
; Normalization cannot overflow signed i64.
(push)(assert (or (< m lo) (> m hi)))(check-sat)(pop)
; Nonnegative remainder is unchanged.
(push)(assert (and (>= r 0) (distinct m r)))(check-sat)(pop)
; Negative remainder is translated by exactly one divisor.
(push)(assert (and (< r 0) (distinct (- m r) d)))(check-sat)(pop)
; Zero maps to zero, including d=1.
(push)(assert (and (= r 0) (distinct m 0)))(check-sat)(pop)
; Feasibility and mutation controls: omitted adjustment, unconditional adjustment.
(push)(assert (and (= a (- 7)) (= d 3) (= r (- 1)) (= m 2)))(check-sat)(pop)
(push)(assert (and (< r 0) (>= m 0)))(check-sat)(pop)
(push)(assert (and (>= r 0) (>= (+ r d) d) (< m d)))(check-sat)(pop)
