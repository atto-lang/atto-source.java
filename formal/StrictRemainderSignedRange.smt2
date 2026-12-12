; Abstract mathematical signed-i64 remainder normalization for all nonzero divisors.
; Assumes truncating remainder sign and magnitude. Not compiler refinement.
(set-logic QF_LIA)
(declare-const a Int)
(declare-const d Int)
(declare-const r Int)
(define-fun lo () Int (- 9223372036854775808))
(define-fun hi () Int 9223372036854775807)
(define-fun mag () Int (ite (> d 0) d (- d)))
(assert (and (<= lo a) (<= a hi) (<= lo d) (<= d hi) (distinct d 0)))
(assert (and (< (- mag) r) (< r mag) (=> (>= a 0) (>= r 0)) (=> (<= a 0) (<= r 0))))
(define-fun m () Int (ite (>= r 0) r (ite (> d 0) (+ r d) (- r d))))
; Remainder and result stay in signed width, even when |d| is 2^63.
(push)(assert (or (< r lo) (> r hi)))(check-sat)(pop)
(push)(assert (or (< m 0) (>= m mag)))(check-sat)(pop)
(push)(assert (or (< m lo) (> m hi)))(check-sat)(pop)
; At most one signed divisor adjustment; no need to represent abs(MIN).
(push)(assert (and (>= r 0) (distinct m r)))(check-sat)(pop)
(push)(assert (and (< r 0) (> d 0) (distinct (- m r) d)))(check-sat)(pop)
(push)(assert (and (< r 0) (< d 0) (distinct (- r m) d)))(check-sat)(pop)
(push)(assert (and (= d lo) (< r 0) (or (< (- r d) 0) (> (- r d) hi))))(check-sat)(pop)
(push)(assert (and (= r 0) (distinct m 0)))(check-sat)(pop)
; Nonvacuity and deliberate errors, including the most negative divisor.
(push)(assert (and (= a (- 7)) (= d (- 3)) (= r (- 1)) (= m 2)))(check-sat)(pop)
(push)(assert (and (= d lo) (= a (- 1)) (= r (- 1)) (= m hi)))(check-sat)(pop)
(push)(assert (and (< r 0) (< d 0) (< (+ r d) 0) (>= m 0)))(check-sat)(pop)
(push)(assert (and (= d lo) (< r 0) (< d 0) (distinct (- d) d) (> (- d) hi)))(check-sat)(pop)
(push)(assert (and (< r 0) (>= m 0)))(check-sat)(pop)
