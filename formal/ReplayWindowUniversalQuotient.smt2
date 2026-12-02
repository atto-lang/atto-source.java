; All-capacity relative replay fold quotient certificate.
; Assumes Euclidean decomposition n = q*cap + r, 0 <= r < cap.
; The linear witness proves r+d = k*cap+f with k in {0,1,2} and
; 0 <= f < cap; hence n+d = (q+k)*cap+f by substitution.
; Euclidean remainder uniqueness then gives f=(n+d) mod cap.
; No claim about compiler lowering, collection storage, or concurrency.
(set-logic QF_LIA)
(declare-const c Int)
(declare-const r Int)
(declare-const d Int)
(define-fun t () Int (+ r d))
(define-fun f () Int (ite (< t c) t (ite (< t (* 2 c)) (- t c) (- t (* 2 c)))))
(define-fun k () Int (ite (< t c) 0 (ite (< t (* 2 c)) 1 2)))
(assert (and (<= 1 c) (<= c 2097152) (<= 0 r) (< r c) (<= 0 d)))
(push)
(assert (<= d (* 2 c)))
(push)
(assert (or (< f 0) (>= f c)))
(check-sat)
(pop)
(push)
(assert (and (= k 0) (distinct t f)))
(check-sat)
(pop)
(push)
(assert (and (= k 1) (distinct t (+ f c))))
(check-sat)
(pop)
(push)
(assert (and (= k 2) (distinct t (+ f (* 2 c)))))
(check-sat)
(pop)
; Mutation: only one subtraction at the second wrap.
(push)
(assert (and (>= t (* 2 c)) (>= (- t c) c)))
(check-sat)
(pop)
(pop)
; Mutation: relaxed distance bound permits an invalid folded index.
(push)
(assert (and (<= d (* 3 c)) (>= f c)))
(check-sat)
(pop)
