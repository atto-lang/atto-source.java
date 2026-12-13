; Inductive abstract arm cleanup protocol: arbitrary natural depth and counts.
; Sequential atomic transitions, no implementation, concurrency or liveness claim.
(set-logic QF_LIA)
(declare-const depth Int)
(declare-const pending Bool)
(declare-const target Int)
(declare-const total Int)
(declare-const remaining Int)
(declare-const done Int)
(declare-const active Bool)
(declare-const epoch Int)
(declare-const receipt Int)
(declare-const payload Int)
(declare-const supplied Int)
(declare-const count Int)
(declare-const action Int)
(define-fun inv ((d Int) (p Bool) (t Int) (n Int) (r Int) (c Int) (a Bool) (e Int)) Bool
  (and (>= d 0) (>= e 0)
       (ite p (and (> d 0) (= t d) (>= r 0) (>= c 0) (= n (+ r c))
                   (=> a (and (> r 0) (> e 0))))
              (and (= t 0) (= n 0) (= r 0) (= c 0) (not a)))))
(assert (inv depth pending target total remaining done active epoch))
; 0 enter, 1 return, 2 begin cleanup, 3 acknowledge, 4 join, 5 suspend/no-op.
(define-fun enter () Bool (and (= action 0) (not pending)))
(define-fun ret () Bool (and (= action 1) (not pending) (> depth 0) (>= count 0)))
(define-fun begin () Bool (and (= action 2) pending (not active) (> remaining 0)))
(define-fun ack () Bool (and (= action 3) pending active (= receipt epoch)))
(define-fun join () Bool (and (= action 4) pending (not active) (= remaining 0)))
(define-fun nd () Int (ite enter (+ depth 1) (ite join (- depth 1) depth)))
(define-fun np () Bool (or ret (and pending (not join))))
(define-fun nt () Int (ite ret depth (ite join 0 target)))
(define-fun nn () Int (ite ret count (ite join 0 total)))
(define-fun nr () Int (ite ret count (ite join 0 (ite ack (- remaining 1) remaining))))
(define-fun nc () Int (ite ret 0 (ite join 0 (ite ack (+ done 1) done))))
(define-fun na () Bool (or begin (and active (not ack))))
(define-fun ne () Int (ite begin (+ epoch 1) epoch))
(define-fun nv () Int (ite ret supplied payload))
; Base and induction, unbounded integers.
(push)(assert (not (inv 0 false 0 0 0 0 false 0)))(check-sat)(pop)
(push)(assert (not (inv nd np nt nn nr nc na ne)))(check-sat)(pop)
; Acknowledge exactly one obligation and retain result and scope.
(push)(assert ack)(assert (or (distinct nr (- remaining 1)) (distinct nc (+ done 1)) na (distinct nv payload) (distinct nt target)))(check-sat)(pop)
; No early join or join while cleanup active.
(push)(assert join)(assert (or (> remaining 0) active (distinct done total) (distinct nd (- depth 1)) (distinct nv payload)))(check-sat)(pop)
; Stale acknowledgment and suspend are no-ops.
(push)(assert (and (= action 3) (distinct receipt epoch)))(assert (or (distinct nr remaining) (distinct nc done) (distinct na active) (distinct ne epoch) (distinct nv payload)))(check-sat)(pop)
(push)(assert (= action 5))(assert (or (distinct nd depth) (distinct np pending) (distinct nt target) (distinct nn total) (distinct nr remaining) (distinct nc done) (distinct na active) (distinct ne epoch) (distinct nv payload)))(check-sat)(pop)
; A new cleanup cannot start before the previous one completes.
(push)(assert begin)(assert (or active (not na) (distinct ne (+ epoch 1)) (distinct nr remaining) (distinct nc done)))(check-sat)(pop)
; A pending result cannot be overwritten.
(push)(assert pending)(assert (or ret enter (distinct nv payload)))(check-sat)(pop)
; No duplicate acknowledgment can change an inactive cleanup.
(push)(assert (and (= action 3) (not active)))(assert (or (distinct nr remaining) (distinct nc done)))(check-sat)(pop)
; Controls: stale-receipt acceptance, eager join, duplicate ack are distinguishable.
(push)(assert (and (= action 3) pending active (distinct receipt epoch) (not ack)))(check-sat)(pop)
(push)(assert (and (= action 4) pending (> remaining 0) (not join)))(check-sat)(pop)
(push)(assert (and (= action 3) pending (not active) (= receipt epoch) (> done 0) (not ack)))(check-sat)(pop)
