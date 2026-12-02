; Bounded relative index fold for all legal capacities. Model only.
; The starting remainder r is assumed canonical: 0 <= r < c.
(set-logic QF_LIA)
(declare-const c Int)
(declare-const r Int)
(declare-const d Int)
(declare-const candidate Int)
(assert (and (<= 1 c) (<= c 2097152) (<= 0 r) (< r c) (<= 0 d) (<= d (+ c c))))
(define-fun x () Int (+ r d))
(define-fun twice () Int (+ c c))
(define-fun fold () Int (ite (< x c) x (ite (< x twice) (- x c) (- x twice))))
(define-fun single () Int (ite (< x c) x (- x c)))
; At most two capacity subtractions suffice.
(push)(assert (or (< x 0) (>= x (+ c c c))))(check-sat)(pop)
; Result is canonical.
(push)(assert (or (< fold 0) (>= fold c)))(check-sat)(pop)
; Result is congruent via one of the three possible bounded offsets.
(push)(assert (not (or (= fold x) (= (+ fold c) x) (= (+ fold twice) x))))(check-sat)(pop)
; Any canonical result obtained by zero, one or two subtractions is unique.
(push)(assert (and (<= 0 candidate) (< candidate c) (or (= candidate x) (= (+ candidate c) x) (= (+ candidate twice) x))))(assert (distinct candidate fold))(check-sat)(pop)
; Bounded machine arithmetic in the relative fold fits positive signed i32.
(push)(assert (or (> x 2147483647) (> twice 2147483647)))(check-sat)(pop)
; Mutation: single subtraction fails at the upper distance boundary.
(push)(assert (= d twice))(assert (>= single c))(check-sat)(pop)
; Mutation: using <= at the first boundary admits out-of-range result.
(push)(assert (= x c))(assert (>= (ite (<= x c) x (ite (< x twice) (- x c) (- x twice))) c))(check-sat)(pop)
