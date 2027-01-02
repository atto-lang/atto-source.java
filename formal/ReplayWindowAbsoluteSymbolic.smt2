; All legal ReplayWindow capacities, absolute offsets and relative distances.
; Reference arithmetic only; not a proof of Atto lowering or array/runtime behavior.
(set-logic QF_NIA)
(set-option :timeout 20000)
(declare-const c Int)
(declare-const n Int)
(declare-const d Int)
(assert (and (<= 1 c) (<= c 2097152) (<= 0 n) (<= 0 d)
             (<= d (* 2 c)) (<= (+ n d) 2147483647)))
; n = q*c + r with 0 <= r < c defines r = n mod c. Naming q and r keeps the
; products linear in one monomial, so older solvers decide the query at once.
(declare-const q Int)
(declare-const r Int)
(assert (and (= n (+ (* q c) r)) (<= 0 r) (< r c)))
(define-fun z () Int (+ r d))
(define-fun fold () Int
  (ite (< z c) z (ite (< z (* 2 c)) (- z c) (- z (* 2 c)))))
; fold differs from n+d by a multiple of c for every admitted capacity. With the
; range check below, uniqueness of the remainder gives fold = (n+d) mod c.
(define-fun multiple () Int (- (+ n d) fold))
(push)
(assert (and (distinct multiple (* q c))
             (distinct multiple (* (+ q 1) c))
             (distinct multiple (* (+ q 2) c))))
(check-sat)
(pop)
; Range is independently checked, not assumed.
(push)
(assert (or (< fold 0) (>= fold c)))
(check-sat)
(pop)
; A valid maximum-capacity two-subtraction boundary is reachable.
(push)
(assert (and (= c 2097152) (= n (- c 1)) (= d (* 2 c)) (= fold (- c 1))))
(check-sat)
(pop)
; Mutation: omit the second subtraction; a counterexample must exist.
(push)
(assert (>= z (* 2 c)))
(assert (distinct (- z c) (mod (+ n d) c)))
(check-sat)
(pop)
