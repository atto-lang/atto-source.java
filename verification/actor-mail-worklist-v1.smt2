; Abstract occurrence-counting worklist. No actual AST or Java refinement proof.
(set-logic QF_LIA)
(declare-const s Int) ; scheduled occurrences
(declare-const p Int) ; popped occurrences
(declare-const q Int) ; pending occurrences
(declare-const k Int) ; children of popped node
(define-fun inv () Bool (and (<= 1 s) (<= s 256) (<= 0 p) (<= 0 q) (= s (+ p q))))
(define-fun step () Bool (and inv (> q 0) (<= 0 k) (<= k (- 256 s))))
(define-fun sn () Int (+ s k))
(define-fun pn () Int (+ p 1))
(define-fun qn () Int (+ (- q 1) k))
; Base case.
(push)
(assert (not (and (<= 1 1) (<= 1 256) (<= 0 0) (<= 0 1) (= 1 (+ 0 1)))))
(check-sat)
(pop)
; Inductive invariant.
(push)
(assert (and step (not (and (<= 1 sn) (<= sn 256) (<= 0 pn) (<= 0 qn) (= sn (+ pn qn))))))
(check-sat)
(pop)
; At most 256 pending, before or after.
(push)
(assert (and step (or (> q 256) (> qn 256))))
(check-sat)
(pop)
; A completed traversal consumed exactly all scheduled occurrences.
(push)
(assert (and inv (= q 0) (distinct s p)))
(check-sat)
(pop)
; Strict termination rank decreases for every successful pop.
(push)
(assert (and step (>= (- 256 pn) (- 256 p))))
(check-sat)
(pop)
; Negative control: reserve budget only when popping, wide node overflows queue.
(push)
(assert (and inv (> q 0) (< p 256) (<= 0 k) (> qn 256)))
(check-sat)
(pop)
; Negative control: off-by-one permits 257 occurrences.
(push)
(assert (and inv (> q 0) (<= 0 k) (<= k (- 257 s)) (> sn 256)))
(check-sat)
(pop)
