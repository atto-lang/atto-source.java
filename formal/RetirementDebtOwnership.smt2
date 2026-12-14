; Reference for logical retirement debt retained beyond actor deregistration.
; One frozen debt record; atomic operations, pre-effect refund faults.
; Recovery ledger lives independently of actor cell; no disk-crash guarantee.
; Physical receipt authentication/completeness is assumed external.
(set-logic QF_LIA)
(declare-const size Int)
(declare-const owner Int)
(declare-const generation Int)
(declare-const requestedOwner Int)
(declare-const requestedGeneration Int)
(declare-const p Int) ; 0 actor-owned draining, 1 recovery-owned, 2 settled
(declare-const pending Int)
(declare-const debt Int)
(declare-const refunded Int)
(declare-const removed Bool)
(declare-const op Int) ; 0 receipt, 1 handoff, 2 deregister, 3 recover
(declare-const fault Bool)
(define-fun valid ((p Int) (n Int) (d Int) (r Int) (x Bool)) Bool
  (and (<= 0 p) (<= p 2) (>= n 0) (>= d 0) (>= r 0) (= (+ d r) size)
       (=> (< p 2) (= r 0)) (=> (= p 2) (= d 0))
       (=> (> p 0) (= n 0)) (=> x (> p 0))))
(assert (and (>= size 0) (> owner 0) (> generation 0)))
(assert (valid p pending debt refunded removed))
(define-fun receipt () Bool (and (= op 0) (= p 0) (> pending 0)))
(define-fun handoff () Bool (and (= op 1) (= p 0) (= pending 0)))
(define-fun deregister () Bool (and (= op 2) (> p 0) (not removed)))
(define-fun recover () Bool (and (= op 3) (= p 1) (= requestedOwner owner) (= requestedGeneration generation) (not fault)))
(define-fun np () Int (ite handoff 1 (ite recover 2 p)))
(define-fun nn () Int (ite receipt (- pending 1) pending))
(define-fun nd () Int (ite recover 0 debt))
(define-fun nr () Int (ite recover (+ refunded debt) refunded))
(define-fun nx () Bool (or removed deregister))
; 1 initialization for arbitrary nonnegative receipt count, 2 induction.
(push)(assert (not (valid 0 pending size 0 false)))(check-sat)(pop)
(push)(assert (not (valid np nn nd nr nx)))(check-sat)(pop)
; 3 handoff never discards debt or outstanding receipts.
(push)(assert handoff)(assert (or (distinct np 1) (> pending 0) (distinct nd debt) (distinct nr refunded) (distinct nx removed)))(check-sat)(pop)
; 4 deregistration requires independent recovery ownership or settlement.
(push)(assert deregister)(assert (or (= p 0) (distinct nd debt) (distinct nr refunded) (not nx)))(check-sat)(pop)
; 5 wrong owner or generation cannot consume recovery authority.
(push)(assert (= op 3))(assert (or (distinct requestedOwner owner) (distinct requestedGeneration generation)))(assert (or (distinct np p) (distinct nd debt) (distinct nr refunded)))(check-sat)(pop)
; 6 pre-effect failure preserves retry, 7 recovery transfers exactly debt.
(push)(assert (= op 3))(assert fault)(assert (or (distinct np p) (distinct nd debt) (distinct nr refunded)))(check-sat)(pop)
(push)(assert recover)(assert (or (distinct p 1) (distinct np 2) (distinct nd 0) (distinct nr (+ refunded debt)) (distinct nx removed)))(check-sat)(pop)
; 8 settled debt is immutable, 9 removed actor cannot be revived.
(push)(assert (= p 2))(assert (or (distinct np p) (distinct nn pending) (distinct nd debt) (distinct nr refunded)))(check-sat)(pop)
(push)(assert removed)(assert (not nx))(check-sat)(pop)
; 10-13 reachable-shape witnesses (not a liveness claim).
(push)(assert handoff)(assert (> debt 0))(check-sat)(pop)
(push)(assert deregister)(assert (= p 1))(assert (> debt 0))(check-sat)(pop)
(push)(assert recover)(assert removed)(assert (> debt 0))(check-sat)(pop)
(push)(assert (= p 1))(assert removed)(assert (= op 3))(assert fault)(assert (> debt 0))(check-sat)(pop)
