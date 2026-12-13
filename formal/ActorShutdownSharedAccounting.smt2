; Shared accounting phase contract, abstract serialized transitions.
; 0=open, 1=sealed, 2=physical accounting clear reached.
; 0=reserve, 1=refund, 2=seal, 3=finish close, 4=wait failure.
; Assumes atomic admission/refund and an external retirement/drain receipt.
; Does not model in-flight reservation races, cleanup exceptions, private
; accounting, liveness, or Java implementation refinement.
(set-logic QF_LIA)
(declare-const phase Int)
(declare-const charge Int)
(declare-const limit Int)
(declare-const bytes Int)
(declare-const op Int)
(declare-const actorsRetired Bool)
(declare-const carriersRetired Bool)
(declare-const drainReached Bool)
(define-fun inv ((p Int) (c Int)) Bool
  (and (<= 0 p 2) (<= 0 c limit) (=> (= p 2) (= c 0))))
(assert (<= 0 limit 9223372036854775807))
(assert (inv phase charge))
(assert (<= 0 op 4))
(assert (<= 0 bytes 9223372036854775807))
(define-fun ready () Bool (and actorsRetired carriersRetired drainReached))
(define-fun finish () Bool (and (= op 3) (= phase 1) ready))
(define-fun reserve () Bool (and (= op 0) (= phase 0) (<= bytes (- limit charge))))
(define-fun refund () Bool (and (= op 1) (= phase 0) (<= bytes charge)))
(define-fun nextPhase () Int (ite finish 2 (ite (and (= op 2) (= phase 0)) 1 phase)))
(define-fun nextCharge () Int (ite finish 0 (ite reserve (+ charge bytes) (ite refund (- charge bytes) charge))))
; Inductive invariant, monotonic phase, seal preserves charge.
(push)(assert (not (inv nextPhase nextCharge)))(check-sat)(pop)
(push)(assert (< nextPhase phase))(check-sat)(pop)
(push)(assert (= op 2))(assert (distinct nextCharge charge))(check-sat)(pop)
; Non-open reserve/refund and failed/incomplete close preserve charge.
(push)(assert (> phase 0))(assert (or (= op 0) (= op 1)))(assert (distinct nextCharge charge))(check-sat)(pop)
(push)(assert (or (= op 4) (and (= op 3) (not ready))))(assert (or (distinct nextPhase phase) (distinct nextCharge charge)))(check-sat)(pop)
; First physical clear requires all three receipts; closed is absorbing.
(push)(assert (< phase 2))(assert (= nextPhase 2))(assert (not ready))(check-sat)(pop)
(push)(assert (= phase 2))(assert (or (distinct nextPhase 2) (distinct nextCharge 0)))(check-sat)(pop)
; Open refund/reserve are exact when admitted.
(push)(assert reserve)(assert (distinct nextCharge (+ charge bytes)))(check-sat)(pop)
(push)(assert refund)(assert (distinct nextCharge (- charge bytes)))(check-sat)(pop)
; Feasibility and mutant witnesses (SAT).
(push)(assert (= phase 0))(assert (= op 2))(assert (> charge 0))(assert (= nextPhase 1))(assert (= nextCharge charge))(check-sat)(pop)
(push)(assert (= phase 1))(assert (= op 1))(assert (> bytes 0))(assert (<= bytes charge))(assert (distinct (- charge bytes) nextCharge))(check-sat)(pop)
(push)(assert (= phase 1))(assert (= op 3))(assert actorsRetired)(assert (not carriersRetired))(assert drainReached)(assert (> charge 0))(assert (distinct 0 nextCharge))(check-sat)(pop)
(push)(assert (= phase 1))(assert (= op 3))(assert ready)(assert (> charge 0))(assert (= nextPhase 2))(assert (= nextCharge 0))(check-sat)(pop)
(push)(assert (= phase 1))(assert (= op 4))(assert (> charge 0))(assert (distinct 0 nextCharge))(check-sat)(pop)
(push)(assert (= phase 0))(assert (= op 0))(assert (> bytes 0))(assert reserve)(assert (> nextCharge charge))(check-sat)(pop)
(push)(assert (= phase 0))(assert (= op 1))(assert (> bytes 0))(assert refund)(assert (< nextCharge charge))(check-sat)(pop)
