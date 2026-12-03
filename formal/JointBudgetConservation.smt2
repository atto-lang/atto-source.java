; Abstract atomic two-resource accounting; not an implementation refinement.
(set-logic QF_LIA)
(declare-const l1 Int)
(declare-const l2 Int)
(declare-const u1 Int)
(declare-const u2 Int)
(declare-const r1 Int)
(declare-const r2 Int)
(declare-const c1 Int)
(declare-const c2 Int)
(assert (and (>= u1 0) (>= u2 0) (>= r1 0) (>= r2 0)
             (= (+ u1 r1) l1) (= (+ u2 r2) l2)))
(define-fun admit () Bool (and (>= c1 0) (>= c2 0) (<= c1 r1) (<= c2 r2)))
(define-fun nu1 () Int (ite admit (+ u1 c1) u1))
(define-fun nu2 () Int (ite admit (+ u2 c2) u2))
(define-fun nr1 () Int (ite admit (- r1 c1) r1))
(define-fun nr2 () Int (ite admit (- r2 c2) r2))
; Both conserved sums remain exact.
(push)(assert (or (distinct (+ nu1 nr1) l1) (distinct (+ nu2 nr2) l2)))(check-sat)(pop)
; No negative remainder or cumulative overrun.
(push)(assert (or (< nr1 0) (< nr2 0) (> nu1 l1) (> nu2 l2)))(check-sat)(pop)
; Cumulative accounting is monotone.
(push)(assert (or (< nu1 u1) (< nu2 u2)))(check-sat)(pop)
; Rejection is atomic across both resources.
(push)(assert (and (not admit) (or (distinct nu1 u1) (distinct nu2 u2) (distinct nr1 r1) (distinct nr2 r2))))(check-sat)(pop)
; An admitted zero vector changes neither resource.
(push)(assert (and (= c1 0) (= c2 0) (or (distinct nu1 u1) (distinct nu2 u2) (distinct nr1 r1) (distinct nr2 r2))))(check-sat)(pop)
; Charging only the first resource leaves the second unchanged.
(push)(assert (and admit (= c2 0) (or (distinct nu2 u2) (distinct nr2 r2))))(check-sat)(pop)
; Charging both full remainders exhausts both allowances.
(push)(assert (and (= c1 r1) (= c2 r2) (or (distinct nr1 0) (distinct nr2 0) (distinct nu1 l1) (distinct nu2 l2))))(check-sat)(pop)
; Nonvacuity: both resources can be charged simultaneously.
(push)(assert (and admit (> c1 0) (> c2 0)))(check-sat)(pop)
; Nonvacuity: a valid first charge and rejected second charge leave both unchanged.
(push)(assert (and (> c1 0) (<= c1 r1) (> c2 r2) (= nu1 u1) (= nu2 u2)))(check-sat)(pop)
; Nonvacuity: zero remaining resources admit the zero vector.
(push)(assert (and (= r1 0) (= r2 0) (= c1 0) (= c2 0) admit))(check-sat)(pop)
