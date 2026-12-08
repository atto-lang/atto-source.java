; Abstract one-slot, owner-thread prechecked-program lease transition.
; Assumes synchronous operations, exact identity/text equality and no Java
; ThreadLocal substitution. Not a JVM memory-ordering or compiler proof.
(set-logic QF_LIA)
(declare-const phase Int) ; 0 empty, 1 unused, 2 consumed
(declare-const next Int)
(declare-const action Int) ; 0 open, 1 consume, 2 close
(declare-const owner Bool)
(declare-const identity Bool)
(declare-const source Bool)
(declare-const scopeMatches Bool)
(declare-const accepted Bool)
(assert (and (<= 0 phase) (<= phase 2)))
(define-fun transition () Bool
  (or
    (and (= action 0) (= accepted (and owner (= phase 0)))
         (= next (ite accepted 1 phase)))
    (and (= action 1) (= accepted (and owner (= phase 1) identity source))
         (= next (ite (and owner (= phase 1)) 2 phase)))
    (and (= action 2) (= accepted (and owner scopeMatches (not (= phase 0))))
         (= next (ite accepted 0 phase)))))
; State range is inductive.
(push) (assert transition) (assert (not (and (<= 0 next) (<= next 2)))) (check-sat) (pop)
; An accepted consume requires exact source identity and text.
(push) (assert transition) (assert (= action 1)) (assert accepted) (assert (or (not identity) (not source))) (check-sat) (pop)
; A mismatched owner-thread attempt still consumes the lease.
(push) (assert transition) (assert (= action 1)) (assert owner) (assert (= phase 1)) (assert (not accepted)) (assert (distinct next 2)) (check-sat) (pop)
; A consumed lease cannot be consumed again without an intervening close/open.
(push) (assert transition) (assert (= action 1)) (assert (= phase 2)) (assert accepted) (check-sat) (pop)
; Nested open cannot replace a live lease.
(push) (assert transition) (assert (= action 0)) (assert (> phase 0)) (assert (or accepted (distinct next phase))) (check-sat) (pop)
; Wrong-thread or stale-scope close cannot mutate this owner's slot.
(push) (assert transition) (assert (= action 2)) (assert (or (not owner) (not scopeMatches))) (assert (distinct next phase)) (check-sat) (pop)
; Other-thread operations cannot mutate this owner's slot.
(push) (assert transition) (assert (not owner)) (assert (distinct next phase)) (check-sat) (pop)
; Nonvacuity: exact unused lease can be consumed.
(push) (assert transition) (assert (= action 1)) (assert accepted) (check-sat) (pop)
; Nonvacuity: owner closes a consumed scope.
(push) (assert transition) (assert (= action 2)) (assert (= phase 2)) (assert accepted) (assert (= next 0)) (check-sat) (pop)
; Mutation: ignoring identity accepts a different code unit.
(push) (assert (= phase 1)) (assert owner) (assert source) (assert (not identity)) (assert (and owner (= phase 1) source)) (check-sat) (pop)
; Mutation: consuming only on success permits a second attempt after mismatch.
(push) (assert (= phase 1)) (assert owner) (assert (not identity)) (assert (= next (ite (and owner (= phase 1) identity source) 2 phase))) (assert (= next 1)) (check-sat) (pop)
; Mutation: omitting scope identity permits stale close to clear another lease.
(push) (assert (= phase 1)) (assert owner) (assert (not scopeMatches)) (assert (= next (ite (and owner (> phase 0)) 0 phase))) (assert (= next 0)) (check-sat) (pop)
