; Abstract nested value-match arm completion, one cleanup obligation per arm.
; No compiler, effect, concurrency, or runtime refinement claim.
(set-logic QF_LIA)
(declare-const depth Int)
(declare-const action Int)
(declare-const pending Bool)
(declare-const cleaned Bool)
(declare-const target Int)
(declare-const payload Int)
(declare-const supplied Int)
(assert (and (<= 0 depth) (<= depth 64) (<= 0 action) (<= action 5)
  (=> pending (and (> depth 0) (= target depth)))
  (=> (not pending) (and (= target 0) (not cleaned)))))
; 0 enter, 1 arm return, 2 cleanup, 3 join, 4 callable return, 5 no-op.
(define-fun enter () Bool (and (= action 0) (not pending) (< depth 64)))
(define-fun arm-return () Bool (and (= action 1) (not pending) (> depth 0)))
(define-fun cleanup () Bool (and (= action 2) pending (not cleaned)))
(define-fun join () Bool (and (= action 3) pending cleaned))
(define-fun function-exit () Bool (and (= action 4) (= depth 0) (not pending)))
(define-fun next-depth () Int (ite enter (+ depth 1) (ite join (- depth 1) depth)))
(define-fun next-pending () Bool (or arm-return (and pending (not join))))
(define-fun next-cleaned () Bool (and next-pending (or cleaned cleanup)))
(define-fun next-target () Int (ite next-pending (ite arm-return depth target) 0))
(define-fun next-payload () Int (ite arm-return supplied payload))
; 1. Inductive well-formedness of depth, target and cleanup state.
(push)(assert (not (and (<= 0 next-depth) (<= next-depth 64)
  (=> next-pending (and (> next-depth 0) (= next-target next-depth)))
  (=> (not next-pending) (and (= next-target 0) (not next-cleaned))))))(check-sat)(pop)
; 2. Arm return sets exact innermost target and payload without callable exit.
(push)(assert arm-return)(assert (or function-exit (distinct next-depth depth) (not next-pending) next-cleaned (distinct next-target depth) (distinct next-payload supplied)))(check-sat)(pop)
; 3. Cleanup is single-use and preserves the pending result.
(push)(assert cleanup)(assert (or (not next-cleaned) (not next-pending) (distinct next-target target) (distinct next-payload payload) (distinct next-depth depth)))(check-sat)(pop)
; 4. No join before cleanup, no second cleanup.
(push)(assert (or (and pending (not cleaned) join) (and cleaned cleanup)))(check-sat)(pop)
; 5. Join consumes one arm only; a nested join retains its enclosing scope.
(push)(assert join)(assert (or (distinct next-depth (- depth 1)) next-pending next-cleaned (distinct next-target 0) (distinct next-payload payload) (and (> depth 1) (= next-depth 0))))(check-sat)(pop)
; 6. Callable return is disjoint from active arm completion.
(push)(assert (and function-exit (or (> depth 0) pending arm-return cleanup join)))(check-sat)(pop)
; 7. An outstanding arm result cannot be replaced by another return or entry.
(push)(assert pending)(assert (or arm-return enter (distinct next-payload payload)))(check-sat)(pop)
; 8. Denied/no-op actions leave the completion state unchanged.
(push)(assert (not (or enter arm-return cleanup join function-exit)))(assert (or (distinct next-depth depth) (distinct next-pending pending) (distinct next-cleaned cleaned) (distinct next-target target) (distinct next-payload payload)))(check-sat)(pop)
; Positive and mutation controls.
(push)(assert (= depth 2))(assert join)(assert (= next-depth 1))(check-sat)(pop)
(push)(assert (= action 3))(assert pending)(assert (not cleaned))(assert (not join))(check-sat)(pop)
(push)(assert (= depth 1))(assert arm-return)(assert (not function-exit))(check-sat)(pop)
