; Bounded reference: one actor, one local and one mailbox reservation, unrelated runtime bytes.
; Atomic gate, authenticated token and physical quiescence are assumptions, not Java implementation proofs.
(set-logic QF_LIA)
(declare-const cap Int)
(declare-const totalCap Int)
(declare-const other Int)
(declare-const x Int)
(declare-const y Int)
(declare-const live Bool)
(declare-const localHeld Bool)
(declare-const mailHeld Bool)
(declare-const authorized Bool)
(declare-const quiescent Bool)
(declare-const op Int)
(assert (and (<= 1 cap) (<= cap totalCap) (<= totalCap 9223372036854775807)
             (<= 0 other) (<= 1 x) (<= 1 y) (<= x cap) (<= y cap)
             (<= 0 op) (<= op 4)))
(define-fun local () Int (ite localHeld x 0))
(define-fun mail () Int (ite mailHeld y 0))
(define-fun used () Int (+ local mail))
(define-fun invariant ((a Bool) (l Bool) (m Bool)) Bool
  (and (=> (not a) (and (not l) (not m)))
       (<= (+ (ite l x 0) (ite m y 0)) cap)
       (<= (+ other (ite l x 0) (ite m y 0)) totalCap)))
(assert (invariant live localHeld mailHeld))
; Reserve checks use subtraction to avoid overflowing a signed machine addition.
(define-fun reserveLocal () Bool (and (= op 0) live authorized (not localHeld)
  (<= x (- cap used)) (<= x (- totalCap other used))))
(define-fun reserveMail () Bool (and (= op 1) live authorized (not mailHeld)
  (<= y (- cap used)) (<= y (- totalCap other used))))
(define-fun releaseLocal () Bool (and (= op 2) authorized localHeld))
(define-fun releaseMail () Bool (and (= op 3) authorized mailHeld))
(define-fun retire () Bool (and (= op 4) live authorized quiescent))
(define-fun nextLive () Bool (and live (not retire)))
(define-fun nextLocal () Bool (and (not retire) (not releaseLocal) (or localHeld reserveLocal)))
(define-fun nextMail () Bool (and (not retire) (not releaseMail) (or mailHeld reserveMail)))
(define-fun nextUsed () Int (+ (ite nextLocal x 0) (ite nextMail y 0)))
(define-fun admitted () Bool (or reserveLocal reserveMail releaseLocal releaseMail retire))
; 1: initially empty actor is valid whenever unrelated bytes fit the runtime.
(push)(assert (<= other totalCap))(assert (not (invariant true false false)))(check-sat)(pop)
; 2: every admitted or rejected operation preserves both caps and retired-state exclusion.
(push)(assert (not (invariant nextLive nextLocal nextMail)))(check-sat)(pop)
; 3: rejected operations do not mutate logical ownership or accounting.
(push)(assert (and (not admitted) (or (distinct live nextLive) (distinct localHeld nextLocal) (distinct mailHeld nextMail))))(check-sat)(pop)
; 4: unauthorized operation cannot change state.
(push)(assert (and (not authorized) admitted))(check-sat)(pop)
; 5: duplicate local release cannot subtract again.
(push)(assert (and (= op 2) (not localHeld) (distinct used nextUsed)))(check-sat)(pop)
; 6: no retirement before physical quiescence.
(push)(assert (and (not quiescent) retire))(check-sat)(pop)
; 7: retirement releases only actor-owned bytes, retaining unrelated runtime bytes.
(push)(assert (and retire (or (distinct nextUsed 0) (distinct (+ other nextUsed) other))))(check-sat)(pop)
; 8: all admitted accounting sums stay in signed 64-bit range.
(push)(assert (or (< nextUsed 0) (> (+ other nextUsed) 9223372036854775807)))(check-sat)(pop)
; 9: an ordinary mailbox admission reaching the actor cap is possible.
(push)(assert (and reserveMail (= nextUsed cap)))(check-sat)(pop)
; 10: mutant independent local/mail checks permit a combined quota breach.
(push)(assert (and live authorized localHeld (not mailHeld) (= op 1)
  (<= y cap) (<= (+ other used y) totalCap) (> (+ used y) cap) (not reserveMail)))(check-sat)(pop)
; 11: mutant per-actor-only admission can exceed global runtime cap.
(push)(assert (and live authorized (not localHeld) (= op 0)
  (<= x (- cap used)) (> (+ other used x) totalCap) (not reserveLocal)))(check-sat)(pop)
; 12: mutant unguarded second release would underflow an empty slice.
(push)(assert (and (= op 2) (not localHeld) (not mailHeld) (< (- used x) 0)))(check-sat)(pop)
