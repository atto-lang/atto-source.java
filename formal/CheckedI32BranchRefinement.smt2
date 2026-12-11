; Abstract interval refinement matching branch-local singleton predicates.
; Integers model widened host endpoint arithmetic, not compiler refinement.
(set-logic QF_LIA)
(declare-const lo Int)
(declare-const hi Int)
(declare-const k Int)
(declare-const x Int)
(declare-const op Int)
(declare-const truth Bool)
(define-fun mn () Int (- 2147483648))
(define-fun mx () Int 2147483647)
(define-fun min2 ((a Int)(b Int)) Int (ite (< a b) a b))
(define-fun max2 ((a Int)(b Int)) Int (ite (> a b) a b))
; op: 0 <, 1 <=, 2 >, 3 >=, 4 eq, 5 neq
(define-fun pred () Bool
  (ite (= op 0) (< x k)
  (ite (= op 1) (<= x k)
  (ite (= op 2) (> x k)
  (ite (= op 3) (>= x k)
  (ite (= op 4) (= x k) (distinct x k)))))))
(define-fun effective () Int
  (ite truth op
  (ite (= op 0) 3 (ite (= op 1) 2
  (ite (= op 2) 1 (ite (= op 3) 0
  (ite (= op 4) 5 4)))))))
(define-fun rawLo () Int
  (ite (= effective 2) (max2 lo (+ k 1))
  (ite (or (= effective 3) (= effective 4)) (max2 lo k)
  (ite (and (= effective 5) (= lo k)) (+ lo 1) lo))))
(define-fun rawHi () Int
  (ite (= effective 0) (min2 hi (- k 1))
  (ite (or (= effective 1) (= effective 4)) (min2 hi k)
  (ite (and (= effective 5) (= hi k)) (- hi 1) hi))))
(define-fun outLo () Int (ite (<= rawLo rawHi) rawLo lo))
(define-fun outHi () Int (ite (<= rawLo rawHi) rawHi hi))
(assert (and (<= mn lo) (<= lo hi) (<= hi mx)
             (<= mn k) (<= k mx) (<= 0 op) (<= op 5)))
; Every selected concrete state is preserved.
(push)
(assert (and (<= lo x) (<= x hi) (= pred truth)))
(assert (or (< x outLo) (> x outHi)))
(check-sat)
(pop)
; All resulting intervals are nonempty subsets of the input.
(push)
(assert (or (< outLo lo) (> outHi hi) (> outLo outHi)))
(check-sat)
(pop)
; A true upper-bound guard enables increment on the full domain.
(push)
(assert (= lo mn)) (assert (= hi mx))
(assert (= k mx)) (assert (= op 0)) (assert truth)
(assert (not (= outHi (- mx 1))))
(check-sat)
(pop)
; A false equality guard at the signed minimum enables negation.
(push)
(assert (= lo mn)) (assert (= hi mx))
(assert (= k mn)) (assert (= op 4)) (assert (not truth))
(assert (not (= outLo (+ mn 1))))
(check-sat)
(pop)
; Controls: strict guard is feasible, interior exclusion is not a narrowing,
; and an impossible branch conservatively falls back rather than underflows.
(push)
(assert (= lo mn)) (assert (= hi mx))
(assert (= k mx)) (assert (= op 0)) (assert truth)
(assert (= x (- mx 1))) (assert pred)
(assert (= outHi x))
(check-sat)
(pop)
(push)
(assert (= lo mn)) (assert (= hi mx))
(assert (= k 0)) (assert (= op 5)) (assert truth)
(assert (= outLo mn)) (assert (= outHi mx))
(check-sat)
(pop)
(push)
(assert (= lo mn)) (assert (= hi mx))
(assert (= k mn)) (assert (= op 0)) (assert truth)
(assert (> rawLo rawHi)) (assert (= outLo mn)) (assert (= outHi mx))
(check-sat)
(pop)
