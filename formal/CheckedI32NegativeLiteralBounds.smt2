; Mathematical contract for recognized nonnegative unary-minus magnitudes.
; The frontend's AST shape and actual compiler refinement are separate obligations.
(set-logic QF_LIA)
(declare-const m Int)
(declare-const x Int)
(define-fun lo () Int (- 2147483648))
(define-fun hi () Int 2147483647)
(define-fun admit () Bool (and (<= 0 m) (<= m 2147483648)))
(define-fun fits ((v Int)) Bool (and (<= lo v) (<= v hi)))
(push)(assert (and admit (not (fits (- m)))))(check-sat)(pop)
(push)(assert (and (>= m 0) (fits (- m)) (not admit)))(check-sat)(pop)
(push)(assert (and admit (fits x) (xor (>= x (- m)) (>= (+ x m) 0))))(check-sat)(pop)
(push)(assert (and admit (fits x) (xor (distinct x (- m)) (distinct (+ x m) 0))))(check-sat)(pop)
; Controls: one beyond signed minimum; accidentally using positive magnitude.
(push)(assert (= m 2147483649))(assert (not (fits (- m))))(check-sat)(pop)
(push)(assert (= m 2147483648))(assert (fits (- m)))(assert (not (fits m)))(check-sat)(pop)
(push)(assert (= m 1))(assert (= x (- 1)))(assert (>= x (- m)))(assert (not (>= x m)))(check-sat)(pop)
