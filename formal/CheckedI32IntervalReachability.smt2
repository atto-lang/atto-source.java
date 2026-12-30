; Mathematical interval reachability model; not a compiler lowering proof.
(set-logic QF_LIA)
(declare-const l Int)
(declare-const h Int)
(declare-const k Int)
(declare-const x Int)
(define-fun mn ((a Int) (b Int)) Int (ite (< a b) a b))
(define-fun mx ((a Int) (b Int)) Int (ite (> a b) a b))
(define-fun inside ((v Int) (a Int) (b Int)) Bool (and (<= a v) (<= v b)))
(assert (and (<= (- 2147483648) l) (<= l h) (<= h 2147483647) (inside k (- 2147483648) 2147483647)))
; Empty intersection cannot contain a reachable concrete value.
(push)(assert (inside x l h))(assert (< x k))(assert (> l (mn h (- k 1))))(check-sat)(pop)
(push)(assert (inside x l h))(assert (>= x k))(assert (> (mx l k) h))(check-sat)(pop)
; Both comparison refinements preserve all satisfying inputs.
(push)(assert (inside x l h))(assert (< x k))(assert (not (inside x l (mn h (- k 1)))))(check-sat)(pop)
(push)(assert (inside x l h))(assert (>= x k))(assert (not (inside x (mx l k) h)))(check-sat)(pop)
; Equality and exclusion at a singleton boundary.
(push)(assert (inside x l h))(assert (= x k))(assert (not (inside x (mx l k) (mn h k))))(check-sat)(pop)
(push)(assert (inside x l h))(assert (= l k))(assert (distinct x k))(assert (not (inside x (+ l 1) h)))(check-sat)(pop)
(push)(assert (inside x l h))(assert (= h k))(assert (distinct x k))(assert (not (inside x l (- h 1))))(check-sat)(pop)
; Controls: mistaken strict upper bound, mistaken inclusive lower bound,
; and excluding an interior point by dropping the entire lower half.
(push)(assert (inside x l h))(assert (= x k))(assert (not (inside x l (mn h (- k 1)))))(check-sat)(pop)
(push)(assert (inside x l h))(assert (= x k))(assert (not (inside x (mx l (+ k 1)) h)))(check-sat)(pop)
(push)(assert (inside x l h))(assert (< l k))(assert (< k h))(assert (< x k))(assert (not (inside x (+ k 1) h)))(check-sat)(pop)
