; Abstract affine transport lease contract, not a JNI/NIO implementation proof.
; phase: 0=open, 1=revoked/draining, 2=retired. Epoch never wraps.
(set-logic QF_LIA)
(declare-const phase Int)
(declare-const epoch Int)
(declare-const owner Int)
(declare-const inflight Int)
(declare-const tokenEpoch Int)
(declare-const tokenOwner Int)
(declare-const op Int)
(declare-const target Int)
(define-fun M () Int 9223372036854775807)
(define-fun inv ((p Int) (e Int) (o Int) (n Int)) Bool
  (and (<= 0 p) (<= p 2) (<= 1 e) (<= e M) (<= 0 o)
       (<= 0 n) (<= n 2) (=> (= p 2) (= n 0))))
(assert (inv phase epoch owner inflight))
(assert (and (<= 0 op) (<= op 5) (<= 0 target)))
; begin, finish, transfer, revoke, retire, reissue.
(define-fun begin () Bool (and (= op 0) (= phase 0) (= tokenEpoch epoch) (= tokenOwner owner) (< inflight 2)))
(define-fun finish () Bool (and (= op 1) (> inflight 0)))
(define-fun transfer () Bool (and (= op 2) (= phase 0) (= tokenEpoch epoch) (= tokenOwner owner) (= inflight 0) (< epoch M)))
(define-fun revoke () Bool (and (= op 3) (= phase 0) (= tokenEpoch epoch) (= tokenOwner owner)))
(define-fun retire () Bool (and (= op 4) (= phase 1) (= inflight 0)))
(define-fun reissue () Bool (and (= op 5) (= phase 2) (< epoch M)))
(define-fun p2 () Int (ite revoke 1 (ite retire 2 (ite reissue 0 phase))))
(define-fun e2 () Int (ite (or transfer reissue) (+ epoch 1) epoch))
(define-fun o2 () Int (ite (or transfer reissue) target owner))
(define-fun n2 () Int (+ inflight (ite begin 1 (ite finish (- 1) 0))))
; Inductive preservation and nonwrapping epochs.
(push)(assert (not (inv p2 e2 o2 n2)))(check-sat)(pop)
(push)(assert (< e2 epoch))(check-sat)(pop)
(push)(assert (= epoch M))(assert (or transfer reissue))(check-sat)(pop)
; A stale or foreign token never authorizes begin/transfer/revoke.
(push)(assert (or (distinct tokenEpoch epoch) (distinct tokenOwner owner)))(assert (or begin transfer revoke))(check-sat)(pop)
; Revoked/retired entries cannot admit new I/O or transfers.
(push)(assert (distinct phase 0))(assert (or begin transfer))(check-sat)(pop)
; Outstanding operations preclude ownership transfer and physical retirement.
(push)(assert (> inflight 0))(assert (or transfer retire reissue))(check-sat)(pop)
; Transfer and reissue invalidate all tokens with the previous epoch.
(push)(assert (or transfer reissue))(assert (<= e2 epoch))(check-sat)(pop)
; Retirement is reachable only after draining, and cannot admit new work.
(push)(assert retire)(assert (or (distinct n2 0) (distinct p2 2)))(check-sat)(pop)
; Non-admitted operations leave the state unchanged.
(push)(assert (not (or begin finish transfer revoke retire reissue)))(assert (or (distinct p2 phase) (distinct e2 epoch) (distinct o2 owner) (distinct n2 inflight)))(check-sat)(pop)
; Nonvacuity controls: authorized begin, drained transfer, drained retirement, reissue.
(push)(assert begin)(check-sat)(pop)
(push)(assert transfer)(check-sat)(pop)
(push)(assert retire)(check-sat)(pop)
(push)(assert reissue)(check-sat)(pop)
; A candidate lacking the drain condition would admit retirement with work outstanding.
(push)(assert (= phase 1))(assert (> inflight 0))(assert (= op 4))(assert (not retire))(check-sat)(pop)
