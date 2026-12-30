; Pure mathematical model of the candidate interval domain, not a compiler proof.
(set-logic QF_LIA)
(declare-const l Int)(declare-const h Int)(declare-const k Int)(declare-const x Int)
(declare-const a Int)(declare-const b Int)
(define-fun min2 ((p Int)(q Int)) Int (ite (< p q) p q))
(define-fun max2 ((p Int)(q Int)) Int (ite (> p q) p q))
(define-fun mem ((v Int)(p Int)(q Int)) Bool (and (<= p v)(<= v q)))
(define-fun dom ((p Int)(q Int)) Bool (or (and (= p 1)(= q 0)) (and (<= (- 2147483648) p)(<= p q)(<= q 2147483647))))
(assert (and (dom l h)(dom a b)(mem k (- 2147483648) 2147483647)))
; Six true predicate transfer rules (false uses complement).
(push)(assert (mem x l h))(assert (< x k))(assert (not (mem x l (min2 h (- k 1)))))(check-sat)(pop)
(push)(assert (mem x l h))(assert (<= x k))(assert (not (mem x l (min2 h k))))(check-sat)(pop)
(push)(assert (mem x l h))(assert (> x k))(assert (not (mem x (max2 l (+ k 1)) h)))(check-sat)(pop)
(push)(assert (mem x l h))(assert (>= x k))(assert (not (mem x (max2 l k) h)))(check-sat)(pop)
(push)(assert (mem x l h))(assert (= x k))(assert (not (mem x (max2 l k) (min2 h k))))(check-sat)(pop)
(push)(assert (mem x l h))(assert (distinct x k))(assert (not (mem x (ite (= l k) (+ l 1) l) (ite (= h k) (- h 1) h))))(check-sat)(pop)
; Bottom-aware hull and intersection.
(define-fun jl () Int (ite (> l h) a (ite (> a b) l (min2 l a))))
(define-fun jh () Int (ite (> l h) b (ite (> a b) h (max2 h b))))
(push)(assert (or (mem x l h)(mem x a b)))(assert (not (mem x jl jh)))(check-sat)(pop)
(push)(assert (not (= (and (mem x l h)(mem x a b)) (mem x (max2 l a) (min2 h b)))))(check-sat)(pop)
; Contradiction, strict extrema, and singleton exclusion.
(push)(assert (mem x (max2 l k) (min2 h (- k 1))))(check-sat)(pop)
(push)(assert (mem x l (min2 h (- (- 2147483648) 1))))(check-sat)(pop)
(push)(assert (mem x (max2 l (+ 2147483647 1)) h))(check-sat)(pop)
(push)(assert (= l k))(assert (= h k))(assert (mem x (+ l 1) (- h 1)))(check-sat)(pop)
; Defective controls: inclusive bound, intersection substituted for hull,
; and deleting a whole half when excluding an interior point.
(push)(assert (mem x l h))(assert (= x k))(assert (not (mem x l (min2 h (- k 1)))))(check-sat)(pop)
(push)(assert (or (mem x l h)(mem x a b)))(assert (not (mem x (max2 l a) (min2 h b))))(check-sat)(pop)
(push)(assert (mem x l h))(assert (< l x k h))(assert (not (mem x (+ k 1) h)))(check-sat)(pop)
