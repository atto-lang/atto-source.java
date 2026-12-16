; Abstract checked i32 guard cases, not a claim about Java lowering.
(set-logic QF_LIA)
(declare-const x Int)
(assert (and (<= (- 2147483648) x) (<= x 2147483647)))
; Unreachable left conjunct, tautological left disjunct, contradiction.
(push)(assert (< x (- 2147483648)))(check-sat)(pop)
(push)(assert (not (>= x (- 2147483648))))(check-sat)(pop)
(push)(assert (and (< x 0) (>= x 0)))(check-sat)(pop)
; Negation must be guarded against the signed minimum.
(push)(assert (distinct x (- 2147483648)))(assert (> (- x) 2147483647))(check-sat)(pop)
; Counterexample if a conservative path analysis loses the exclusion.
(push)(assert (= x (- 2147483648)))(assert (> (- x) 2147483647))(check-sat)(pop)
; Valid negative operand and valid zero remain reachable.
(push)(assert (= x (- 1)))(assert (distinct x (- 2147483648)))(check-sat)(pop)
(push)(assert (= x 0))(assert (distinct x (- 2147483648)))(check-sat)(pop)
