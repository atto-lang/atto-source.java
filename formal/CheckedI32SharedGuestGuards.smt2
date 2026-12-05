; Shared fixture feb5b7b3ddeb226af4a96005c87be33821390470.
; Independent mathematical guard model, not compiler translation validation.
; Expected: 10 unsat, then 21 sat (8 witnesses, 3 mutants, 10 reachable guards).
(set-logic QF_LIA)
(declare-const x Int)
(define-fun lo () Int (- 2147483648))
(define-fun hi () Int 2147483647)
(define-fun in32 ((y Int)) Bool (and (<= lo y) (<= y hi)))
(assert (in32 x))
; upper
(push) (assert (and (< x hi) (not (in32 (+ x 1))))) (check-sat) (pop)
; lower-reversed
(push) (assert (and (< lo x) (not (in32 (- x 1))))) (check-sat) (pop)
; endpoint-negation
(push) (assert (and (not (= x lo)) (not (in32 (- x))))) (check-sat) (pop)
; reversed-upper
(push) (assert (and (> hi x) (not (in32 (+ x 1))))) (check-sat) (pop)
; compound-and
(push) (assert (and (and (> x lo) (< x hi)) (not (in32 (- x))))) (check-sat) (pop)
; compound-false-or
(push) (assert (and (not (or (= x lo) (= x hi))) (not (in32 (- x))))) (check-sat) (pop)
; alternative-hull
(push) (assert (and (or (< x 0) (< x hi)) (not (in32 (+ x 1))))) (check-sat) (pop)
; rhs-and
(push) (assert (and (< x hi) (not (in32 (+ x 1))))) (check-sat) (pop)
; rhs-or
(push) (assert (and (not (= x hi)) (not (in32 (+ x 1))))) (check-sat) (pop)
; reversed-endpoint-exclusion
(push) (assert (and (not (= lo x)) (not (in32 (- x))))) (check-sat) (pop)
; inclusive-upper
(push) (assert (and (= x hi) (<= x hi) (not (in32 (+ x 1))))) (check-sat) (pop)
; wrong-direction
(push) (assert (and (= x hi) (= x hi) (not (in32 (+ x 1))))) (check-sat) (pop)
; interior-exclusion
(push) (assert (and (= x hi) (not (= x 0)) (not (in32 (+ x 1))))) (check-sat) (pop)
; unsafe-or
(push) (assert (and (= x hi) (or (< x 0) (>= x hi)) (not (in32 (+ x 1))))) (check-sat) (pop)
; unsafe-false-and
(push) (assert (and (= x hi) (not (and (< x 0) (< x hi))) (not (in32 (+ x 1))))) (check-sat) (pop)
; unsafe-rhs-and
(push) (assert (and (= x hi) (<= x hi) (not (in32 (+ x 1))))) (check-sat) (pop)
; unsafe-rhs-or
(push) (assert (and (= x hi) (not (< x hi)) (not (in32 (+ x 1))))) (check-sat) (pop)
; min-negation
(push) (assert (and (= x lo) true (not (in32 (- lo))))) (check-sat) (pop)
; inclusive-mutant
(push) (assert (and (= x hi) (<= x hi) (not (in32 (+ x 1))))) (check-sat) (pop)
; unconditional-negation
(push) (assert (and (= x lo) true (not (in32 (- x))))) (check-sat) (pop)
; eager-rhs-or
(push) (assert (and (= x hi) true (not (in32 (+ x 1))))) (check-sat) (pop)
; upper-guard-nonvacuity
(push) (assert (< x hi)) (check-sat) (pop)
; lower-reversed-guard-nonvacuity
(push) (assert (< lo x)) (check-sat) (pop)
; endpoint-negation-guard-nonvacuity
(push) (assert (not (= x lo))) (check-sat) (pop)
; reversed-upper-guard-nonvacuity
(push) (assert (> hi x)) (check-sat) (pop)
; compound-and-guard-nonvacuity
(push) (assert (and (> x lo) (< x hi))) (check-sat) (pop)
; compound-false-or-guard-nonvacuity
(push) (assert (not (or (= x lo) (= x hi)))) (check-sat) (pop)
; alternative-hull-guard-nonvacuity
(push) (assert (or (< x 0) (< x hi))) (check-sat) (pop)
; rhs-and-guard-nonvacuity
(push) (assert (< x hi)) (check-sat) (pop)
; rhs-or-guard-nonvacuity
(push) (assert (not (= x hi))) (check-sat) (pop)
; reversed-endpoint-exclusion-guard-nonvacuity
(push) (assert (not (= lo x))) (check-sat) (pop)
