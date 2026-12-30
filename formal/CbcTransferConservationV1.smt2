; Abstract two-root projection of a move/disposition, arbitrary slot bound.
; For any pair of distinct roots, preserve domain and distinct live locations.
(set-logic QF_LIA)
(declare-const bound Int)
(declare-const a Int)
(declare-const b Int)
(declare-const dest Int)
(assert (> bound 0))
(define-fun valid ((x Int)) Bool (and (>= x (- 2)) (<= x bound) (not (= x 0))))
(define-fun disjoint ((x Int) (y Int)) Bool (or (<= x 0) (<= y 0) (distinct x y)))
(assert (and (valid a) (valid b) (disjoint a b) (not (and (= a (- 2)) (= b (- 2))))))
; Move root a, with a live and destination globally vacant (pair projection).
(push)
(assert (and (> a 0) (> dest 0) (<= dest bound) (distinct dest a) (distinct dest b)))
(assert (not (and (valid dest) (valid b) (disjoint dest b))))
(check-sat)
(pop)
; Drop root a preserves validity and live-location disjointness.
(push)
(assert (> a 0))
(assert (not (and (valid (- 1)) (valid b) (disjoint (- 1) b))))
(check-sat)
(pop)
; Publish a, only when no other root has been returned.
(push)
(assert (and (> a 0) (distinct b (- 2))))
(assert (not (and (valid (- 2)) (valid b) (disjoint (- 2) b) (not (and (= (- 2) (- 2)) (= b (- 2)))))))
(check-sat)
(pop)
; Missing destination guard can alias two live roots.
(push)
(assert (and (> a 0) (> b 0) (= dest b) (not (disjoint dest b))))
(check-sat)
(pop)
; Missing publication guard can return two roots.
(push)
(assert (and (> a 0) (= b (- 2))))
(check-sat)
(pop)
