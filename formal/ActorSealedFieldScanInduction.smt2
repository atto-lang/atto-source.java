; Arbitrary finite prefix length, one queried sealed field, atomic scan.
; h/g are mathematical counts of name matches / valid matches.
; c is a saturated match count; v records any valid matching slot.
; Nominal identity and schema authentication are separate preconditions.
(set-logic QF_LIA)
(declare-const n Int)
(declare-const h Int)
(declare-const g Int)
(declare-const c Int)
(declare-const v Bool)
(declare-const hit Bool)
(declare-const valid Bool)
(define-fun sat2 ((x Int)) Int (ite (>= x 2) 2 x))
(define-fun inv ((n Int) (h Int) (g Int) (c Int) (v Bool)) Bool
  (and (<= 0 g) (<= g h) (<= h n) (= c (sat2 h)) (= v (> g 0))))
(define-fun hn () Int (+ h (ite hit 1 0)))
(define-fun gn () Int (+ g (ite valid 1 0)))
(define-fun cn () Int (sat2 (+ c (ite hit 1 0))))
(define-fun vn () Bool (or v valid))
(define-fun pre () Bool (and (inv n h g c v) (=> valid hit)))
(define-fun admitted () Bool (and (= c 1) v))
; Base, inductive step, exact admission equivalence, duplicate and invalid rejection.
(push) (assert (not (inv 0 0 0 0 false))) (check-sat) (pop)
(push) (assert pre) (assert (not (inv (+ n 1) hn gn cn vn))) (check-sat) (pop)
(push) (assert (inv n h g c v)) (assert (distinct admitted (and (= h 1) (= g 1)))) (check-sat) (pop)
(push) (assert (inv n h g c v)) (assert admitted) (assert (>= h 2)) (check-sat) (pop)
(push) (assert (inv n h g c v)) (assert admitted) (assert (= g 0)) (check-sat) (pop)
; Positive and negative states are reachable in the abstract counting domain.
(push) (assert (inv n h g c v)) (assert admitted) (assert (> n 1000000)) (check-sat) (pop)
(push) (assert (inv n h g c v)) (assert (= h 2)) (assert (= g 1)) (assert (not admitted)) (check-sat) (pop)
; Mutants: first-match, validity ignored, validity without name match, wrapping counter.
(push) (assert (inv n h g c v)) (assert v) (assert (>= h 2)) (check-sat) (pop)
(push) (assert (inv n h g c v)) (assert (= c 1)) (assert (= g 0)) (check-sat) (pop)
(push) (assert (inv n h g c v)) (assert (not hit)) (assert valid) (assert (not (inv (+ n 1) hn gn cn vn))) (check-sat) (pop)
(push) (assert pre) (assert (= c 2)) (assert hit) (assert (not (inv (+ n 1) hn gn 0 vn))) (check-sat) (pop)
