; Abstract structural induction for the checked int match-arm width witness.
; Leaf evidence represents already checked compiler facts, not an AST refinement.
(set-logic QF_LIA)
(declare-const depth Int)
(declare-const kind Int) ; 0 literal, 1 nested, 2 local, 3 binary, 4 other
(declare-const exactLiteral Bool)
(declare-const sameScope Bool)
(declare-const localBinding Bool)
(declare-const immutableVal Bool)
(declare-const declaredInt Bool)
(declare-const allowedOp Bool)
(declare-const leftWitness Bool)
(declare-const rightWitness Bool)
(declare-const leftSafe Bool)
(declare-const rightSafe Bool)
(declare-const sourceInt Bool)
(declare-const annotationAbsentOrInt Bool)
(define-fun leafEvidence () Bool (or (and (= kind 0) exactLiteral) (and (= kind 1) sameScope) (and (= kind 2) localBinding immutableVal declaredInt)))
(define-fun witness () Bool (and (<= 0 depth) (<= depth 64) (or leafEvidence (and (= kind 3) allowedOp leftWitness rightWitness))))
(define-fun accepted () Bool (and witness sourceInt annotationAbsentOrInt))
(define-fun safe () Bool (and (<= 0 depth) (<= depth 64) (ite (= kind 3) (and allowedOp leftSafe rightSafe) leafEvidence)))
(assert (and (<= 0 depth) (<= 0 kind) (<= kind 4)))
; Base case: only eligible leaves, never other expressions.
(push)
(assert (and (not (= kind 3)) witness (not safe)))
(check-sat) ; unsat
(pop)
; Inductive step, assuming admitted children establish their own safety.
(push)
(assert (and (= kind 3) (=> leftWitness leftSafe) (=> rightWitness rightSafe) witness (not safe)))
(check-sat) ; unsat
(pop)
(push)
(assert (and accepted (not sourceInt)))
(check-sat) ; unsat
(pop)
(push)
(assert (and accepted (not annotationAbsentOrInt)))
(check-sat) ; unsat
(pop)
(push)
(assert (and witness (> depth 64)))
(check-sat) ; unsat
(pop)
; Nonvacuity: exact local and both-child arithmetic are admitted.
(push)
(assert (and (= kind 2) localBinding immutableVal declaredInt sourceInt annotationAbsentOrInt (= depth 64) accepted))
(check-sat) ; sat
(pop)
(push)
(assert (and (= kind 3) allowedOp leftWitness rightWitness sourceInt annotationAbsentOrInt (= depth 0) accepted))
(check-sat) ; sat
(pop)
; Mutation witnesses: ignoring one child, lexical scope, or the depth limit.
(push)
(assert (and (= kind 3) allowedOp leftWitness (not rightWitness) (not rightSafe) (= depth 0) (not witness)))
(check-sat) ; sat
(pop)
(push)
(assert (and (= kind 1) (not sameScope) sourceInt annotationAbsentOrInt (= depth 0) (not witness)))
(check-sat) ; sat
(pop)
(push)
(assert (and (= kind 0) exactLiteral (= depth 65) (not witness)))
(check-sat) ; sat
(pop)
