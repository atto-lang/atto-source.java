(set-logic QF_LIA)
; Abstract bounded decimal-state and publication counter rules.
(declare-const n Int)(declare-const digit Int)(declare-const len Int)
(assert (and (<= 0 n 129) (<= 0 digit 9) (<= 0 len 2)))
(define-fun next () Int (+ (* n 10) digit))
(push)(assert (or (< next 0) (> next 1299)))(check-sat)(pop)
(push)(assert (<= next 129))(assert (> next 129))(check-sat)(pop)
(declare-const count Int)(assert (<= 0 count 2097167))
(push)(assert (or (< (+ count 1) 1) (> (+ count 1) 2097168)))(check-sat)(pop)
(declare-const value Int)(assert (<= (- 128) value 127))
(push)(assert (= value (- 129)))(check-sat)(pop)
; No two decimal digits can yield the same numeric value after a fixed prefix.
(declare-const d2 Int)(assert (<= 0 d2 9))
(push)(assert (distinct digit d2))(assert (= next (+ (* n 10) d2)))(check-sat)(pop)
; Control: removing the magnitude limit admits an out-of-range token.
(push)(assert (> next 129))(check-sat)(pop)
