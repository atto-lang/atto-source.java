; Bounded diagnostic retention after an exactly-once error accounting event.
; Abstract integer count models the physical number of distinct failures.
; The implementation retains at most 64 causes and saturates a signed 64-bit
; overflow counter. This model is conditional on unique accounting and does
; not prove lock synchronization, cause identity, liveness or backend code.
(set-logic QF_LIA)
(define-fun cap () Int 64)
(define-fun max-suppressed () Int 9223372036854775807)
(define-fun min2 ((a Int) (b Int)) Int (ite (<= a b) a b))
(define-fun extra ((n Int)) Int (ite (> n cap) (- n cap) 0))
(define-fun inv ((n Int) (kept Int) (suppressed Int)) Bool
 (and (>= n 0) (= kept (min2 n cap)) (= suppressed (min2 (extra n) max-suppressed))))
(define-fun kept-next ((kept Int)) Int (ite (< kept cap) (+ kept 1) kept))
(define-fun suppressed-next ((kept Int) (suppressed Int)) Int
 (ite (and (= kept cap) (< suppressed max-suppressed)) (+ suppressed 1) suppressed))
(define-fun clean ((kept Int) (suppressed Int)) Bool (and (= kept 0) (= suppressed 0)))
(declare-const n Int)
(declare-const k Int)
(declare-const s Int)
(assert (inv n k s))
; Initialization, failed-event induction, successful-event stutter.
(push)(assert (not (inv 0 0 0)))(check-sat)(pop)
(push)(assert (not (inv (+ n 1) (kept-next k) (suppressed-next k s))))(check-sat)(pop)
(push)(assert (not (inv n k s)))(check-sat)(pop)
; Finite representation and no false clean retirement.
(push)(assert (or (< k 0) (> k cap) (< s 0) (> s max-suppressed)))(check-sat)(pop)
(push)(assert (distinct (clean k s) (= n 0)))(check-sat)(pop)
; Exact counts until saturated, lower bound on total after saturation.
(push)(assert (< s max-suppressed))(assert (distinct (+ k s) n))(check-sat)(pop)
(push)(assert (= s max-suppressed))(assert (< n (+ k s)))(check-sat)(pop)
; Positive boundary witnesses.
(push)(assert (= n 63))(assert (= (kept-next k) 64))(assert (= (suppressed-next k s) 0))(check-sat)(pop)
(push)(assert (= n 64))(assert (= (kept-next k) 64))(assert (= (suppressed-next k s) 1))(check-sat)(pop)
(push)(assert (= n (+ cap max-suppressed)))(assert (= (suppressed-next k s) max-suppressed))(check-sat)(pop)
; Fault controls: drop the first error, drop the first overflow,
; increment beyond the signed maximum, reset on successful settlement.
(push)(assert (= n 0))(assert (not (inv (+ n 1) k s)))(check-sat)(pop)
(push)(assert (= n cap))(assert (not (inv (+ n 1) (kept-next k) s)))(check-sat)(pop)
(push)(assert (= s max-suppressed))(assert (not (inv (+ n 1) k (+ s 1))))(check-sat)(pop)
(push)(assert (> n 0))(assert (not (inv n 0 0)))(check-sat)(pop)
