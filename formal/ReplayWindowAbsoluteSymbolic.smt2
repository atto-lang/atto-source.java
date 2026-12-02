; All legal ReplayWindow capacities, absolute offsets and relative distances.
; Reference arithmetic only; not a proof of Atto lowering or array/runtime behavior.
(set-logic QF_NIA)
(set-option :timeout 20000)
(declare-const c Int)
(declare-const n Int)
(declare-const d Int)
(assert (and (<= 1 c) (<= c 2097152) (<= 0 n) (<= 0 d)
             (<= d (* 2 c)) (<= (+ n d) 2147483647)))
(define-fun z () Int (+ (mod n c) d))
(define-fun fold () Int
  (ite (< z c) z (ite (< z (* 2 c)) (- z c) (- z (* 2 c)))))
; Direct absolute remainder equivalence for every admitted capacity.
(push)
(assert (distinct fold (mod (+ n d) c)))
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
