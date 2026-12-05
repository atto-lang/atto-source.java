; Reference: any finite root-to-member inheritance path. A recursive
; structural projection must visit only ordinary protocol nodes.
; Does not prove AST recursion, lookup integrity, or compiler refinement.
(set-logic QF_LIA)
(declare-const depth Int)
(declare-const visitedActor Int)
(declare-const parentAdmitted Bool)
(declare-const actorOnly Bool)
(declare-const entered Bool)
(define-fun inv ((d Int) (a Int) (ok Bool)) Bool
  (and (<= 0 a) (<= a d) (=> ok (= a 0))))
(define-fun nextOk () Bool (and parentAdmitted (not actorOnly)))
(define-fun nextActors () Int (+ visitedActor (ite actorOnly 1 0)))
; Base: no nodes visited.
(push) (assert (not (inv 0 0 true))) (check-sat) (pop)
; Every next edge preserves no actor-only node on admitted paths.
(push) (assert (inv depth visitedActor parentAdmitted))
       (assert (not (inv (+ depth 1) nextActors nextOk))) (check-sat) (pop)
; A denial cannot be repaired by a later ordinary node.
(push) (assert (not parentAdmitted)) (assert nextOk) (check-sat) (pop)
; Actor-only node cannot enter traversal when gate precedes mutation.
(push) (assert (= entered nextOk)) (assert actorOnly) (assert entered) (check-sat) (pop)
; Nonvacuity and positive-depth reachability.
(push) (assert (inv depth visitedActor parentAdmitted)) (assert (> depth 1000000)) (assert nextOk) (check-sat) (pop)
; Mutation: ignore current kind (direct projection bypass).
(push) (assert (inv depth visitedActor parentAdmitted)) (assert parentAdmitted) (assert actorOnly)
       (assert (not (inv (+ depth 1) nextActors parentAdmitted))) (check-sat) (pop)
; Mutation: forget earlier rejection during recursive inheritance.
(push) (assert (inv depth visitedActor parentAdmitted)) (assert (> visitedActor 0)) (assert (not actorOnly))
       (assert (not (inv (+ depth 1) nextActors (not actorOnly)))) (check-sat) (pop)
; Mutation: append traversal entry before checking the actor kind.
(push) (assert actorOnly) (assert parentAdmitted) (assert (= entered parentAdmitted)) (assert entered) (check-sat) (pop)
