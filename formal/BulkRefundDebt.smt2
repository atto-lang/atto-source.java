; Abstract atomic bulk retirement: close admission, drain receipts, refund debt.
; The refund callback is either successful or fails before any external effect.
; A receipt denotes a verified physical cleanup; identity checking is external.
; No liveness, actual runtime refinement, or post-effect failure claim.
(set-logic QF_LIA)
(declare-const initial Int)
(declare-const p Int) ; 0 open, 1 draining, 2 refund pending, 3 settled
(declare-const live Int)
(declare-const debt Int)
(declare-const refunded Int)
(declare-const pending Int)
(declare-const op Int) ; 0 freeze, 1 receipt, 2 drain complete, 3 refund
(declare-const fault Bool)
(define-fun inv ((p Int) (l Int) (d Int) (r Int) (n Int)) Bool
  (and (<= 0 p) (<= p 3) (>= l 0) (>= d 0) (>= r 0) (>= n 0)
       (= (+ l d r) initial)
       (=> (= p 0) (and (= d 0) (= r 0)))
       (=> (> p 0) (= l 0))
       (=> (>= p 2) (= n 0))
       (=> (= p 3) (= d 0))))
(assert (>= initial 0))
(assert (inv p live debt refunded pending))
(define-fun freeze () Bool (and (= p 0) (= op 0)))
(define-fun receipt () Bool (and (= p 1) (= op 1) (> pending 0)))
(define-fun seal () Bool (and (= p 1) (= op 2) (= pending 0)))
(define-fun refund () Bool (and (= p 2) (= op 3) (not fault)))
(define-fun np () Int (ite freeze 1 (ite seal 2 (ite refund 3 p))))
(define-fun nl () Int (ite freeze 0 live))
(define-fun nd () Int (ite freeze live (ite refund 0 debt)))
(define-fun nr () Int (ite refund (+ refunded debt) refunded))
(define-fun nn () Int (ite receipt (- pending 1) pending))
; 1 base, 2 inductive conservation.
(push)(assert (not (inv 0 initial 0 0 pending)))(check-sat)(pop)
(push)(assert (not (inv np nl nd nr nn)))(check-sat)(pop)
; 3 freeze retains every byte and receipt obligation.
(push)(assert freeze)(assert (or (distinct nd live) (distinct nr refunded) (distinct nn pending)))(check-sat)(pop)
; 4 no early refund, 5 failed refund retains debt and retry phase.
(push)(assert refund)(assert (or (distinct p 2) (> pending 0)))(check-sat)(pop)
(push)(assert (= op 3))(assert fault)(assert (or (distinct np p) (distinct nd debt) (distinct nr refunded)))(check-sat)(pop)
; 6 successful refund transfers exactly the frozen debt.
(push)(assert refund)(assert (or (distinct np 3) (distinct nd 0) (distinct nr (+ refunded debt))))(check-sat)(pop)
; 7 settled state is absorbing.
(push)(assert (= p 3))(assert (or (distinct np p) (distinct nl live) (distinct nd debt) (distinct nr refunded) (distinct nn pending)))(check-sat)(pop)
; 8 receipt cannot refund money, 9 no phase regression.
(push)(assert receipt)(assert (or (distinct nn (- pending 1)) (distinct nd debt) (distinct nr refunded)))(check-sat)(pop)
(push)(assert (< np p))(check-sat)(pop)
; 10-13 witnesses for freeze, receipt, failed refund, successful refund.
(push)(assert freeze)(assert (> live 0))(check-sat)(pop)
(push)(assert receipt)(assert (> debt 0))(check-sat)(pop)
(push)(assert (= p 2))(assert (= op 3))(assert fault)(assert (> debt 0))(check-sat)(pop)
(push)(assert refund)(assert (> debt 0))(check-sat)(pop)
