; Integer model of the bounded UTF-8 quoted key scan for canonical valid keys.
(set-logic QF_LIA)
(declare-const cap Int)
(declare-const used Int)
(declare-const cost Int)
(declare-const suffix Int)
(assert (and (>= cap 2) (>= used 2) (<= used cap) (<= 1 cost) (<= cost 4) (>= suffix 0)))
(define-fun remaining () Int (- cap used))
(define-fun admitted () Bool (<= cost remaining))
(push) (assert admitted) (assert (< (- remaining cost) 0)) (check-sat) (pop)
(push) (assert admitted) (assert (> (+ used cost) cap)) (check-sat) (pop)
(push) (assert (not admitted)) (assert (<= (+ used cost suffix) cap)) (check-sat) (pop)
(push) (assert (distinct admitted (<= (+ used cost) cap))) (check-sat) (pop)
; Mutant omits one byte of quote escape.
(push) (assert (= cost 2)) (assert (= remaining 1)) (assert (not admitted)) (check-sat) (pop)
; Key can fit even when surrounding receipt cannot.
(push) (assert admitted) (assert (> (+ used cost suffix) cap)) (check-sat) (pop)
