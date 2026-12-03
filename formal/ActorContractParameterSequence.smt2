; Prefix induction for ordered scalar parameter admission, not Java refinement.
(set-logic QF_AUFLIA)
(declare-const n Int)
(declare-const m Int)
(declare-const k Int)
(declare-const j Int)
(declare-const a (Array Int Int))
(declare-const b (Array Int Int))
; 0/1 = immutable int/bool; 2/3 = mutable int/bool; all other codes denied.
(define-fun valid ((x Int)) Bool (and (<= 0 x) (<= x 3)))
(define-fun slot ((i Int)) Bool (and (valid (select a i)) (valid (select b i)) (= (select a i) (select b i))))
(define-fun range ((i Int) (end Int)) Bool (and (<= 0 i) (< i end)))
(assert (and (<= 0 n) (<= 0 m)))
; Base: an empty prefix cannot contain a bad slot.
(push) (assert (range j 0)) (assert (not (slot j))) (check-sat) (pop)
; Step: assume the old prefix property at arbitrary j, and validate slot k.
(push) (assert (and (<= 0 k) (< k n))) (assert (=> (range j k) (slot j))) (assert (slot k)) (assert (range j (+ k 1))) (assert (not (slot j))) (check-sat) (pop)
; Loop completion: invariant at k=n covers every in-range index.
(push) (assert (= k n)) (assert (=> (range j k) (slot j))) (assert (range j n)) (assert (not (slot j))) (check-sat) (pop)
; Equal arity is an independent precondition, not a consequence of slot checks.
(push) (assert (= n m)) (assert (distinct n m)) (check-sat) (pop)
; Zero-arity positive control; outside-range array contents are irrelevant.
(push) (assert (= n 0)) (assert (= m 0)) (assert (not (slot 0))) (check-sat) (pop)
; Mutation: skip the final slot, permitting a mismatched last parameter.
(push) (assert (= n 2)) (assert (= m n)) (assert (slot 0)) (assert (not (slot 1))) (check-sat) (pop)
; Mutation: compare type only, allowing a mutability mismatch.
(push) (assert (= n 1)) (assert (= m n)) (assert (= (select a 0) 0)) (assert (= (select b 0) 2)) (assert (not (slot 0))) (check-sat) (pop)
; Mutation: equality without admission allows identical unsupported ownership.
(push) (assert (= n 1)) (assert (= m n)) (assert (= (select a 0) 4)) (assert (= (select b 0) 4)) (assert (not (slot 0))) (check-sat) (pop)
; Mutation: use minimum arity and ignore the extra parameter.
(push) (assert (= n 1)) (assert (= m 2)) (assert (slot 0)) (check-sat) (pop)
