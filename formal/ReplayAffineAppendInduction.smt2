; Sequential reference for affine replay append, send, and ACK.
; Observe one arbitrary tracked handle. Other calls may update the window
; but do not change the tracked handle. No allocation, reuse or concurrency.
; all-bytes-valid abstracts the completed preflight scan.
(set-logic QF_LIA)
(declare-const cap Int)
(declare-const floor Int)
(declare-const ack Int)
(declare-const sent Int)
(declare-const next Int)
(declare-const consumed Int)
(declare-const live Bool)
(declare-const event Int)
(declare-const tracked Bool)
(declare-const same-generation Bool)
(declare-const all-bytes-valid Bool)
(declare-const count Int)
(declare-const end Int)

(define-fun limit () Int 2147483647)
(define-fun invariant ((f Int) (a Int) (s Int) (n Int) (used Int) (l Bool)) Bool
  (and (<= 0 f) (<= f a) (<= a s) (<= s n) (<= n limit)
       (<= (- n f) cap) (= used (ite l 0 1))))

(assert (and (<= 1 cap) (<= cap 2097152) (<= 0 event) (<= event 2)))
(define-fun append-entered () Bool (and (= event 0) (or (not tracked) live)))
(define-fun append-ok () Bool
  (and append-entered same-generation all-bytes-valid
       (<= 1 count) (<= count 65536)
       (<= next (- limit count))
       (<= count (- cap (- next ack)))))
(define-fun tracked-consumed () Bool (and append-entered tracked))
(define-fun next-after () Int (ite append-ok (+ next count) next))
(define-fun floor-after () Int
  (ite (and append-ok (> (- next-after floor) cap)) (- next-after cap) floor))
(define-fun sent-after () Int
  (ite (and (= event 1) same-generation (<= sent end) (<= end next)) end sent))
(define-fun ack-after () Int
  (ite (and (= event 2) same-generation (<= ack end) (<= end sent)) end ack))
(define-fun consumed-after () Int (ite tracked-consumed (+ consumed 1) consumed))
(define-fun live-after () Bool (and live (not tracked-consumed)))

; Base case and one-step inductive preservation.
(push)
(assert (not (invariant 0 0 0 0 0 true)))
(check-sat)
(pop)
(assert (invariant floor ack sent next consumed live))
(push)
(assert (not (invariant floor-after ack-after sent-after next-after consumed-after live-after)))
(check-sat)
(pop)
; A moved handle stays moved through all modeled operations.
(push)
(assert (and (not live) (or live-after (distinct consumed-after consumed))))
(check-sat)
(pop)
; Both append return paths consume a live tracked handle exactly once.
(push)
(assert (and (= event 0) tracked live (or live-after (distinct consumed-after 1))))
(check-sat)
(pop)
; Rejecting an append preserves all window offsets.
(push)
(assert (and (= event 0) (not append-ok)
  (or (distinct floor-after floor) (distinct ack-after ack)
      (distinct sent-after sent) (distinct next-after next))))
(check-sat)
(pop)
; Appending cannot manufacture an acknowledgement.
(push)
(assert (and (= event 0) (distinct ack-after ack)))
(check-sat)
(pop)
; Nonvacuity: legal append reaches the maximum endpoint.
(push)
(assert (and tracked live append-ok (= next-after limit)))
(check-sat)
(pop)
; Offset exhaustion alone rejects but still consumes the tracked handle.
(push)
(assert (and tracked-consumed same-generation all-bytes-valid
             (= count 1) (= next limit) (< (- next ack) cap)
             (not append-ok) (not live-after) (= consumed-after 1)))
(check-sat)
(pop)
; Mutant: consuming only on success leaves a rejected handle live.
(push)
(define-fun mutant-live () Bool (and live (not (and tracked append-ok))))
(assert (and tracked-consumed (not append-ok) (distinct mutant-live live-after)))
(check-sat)
(pop)
; Mutant: omit the endpoint guard and a write commits beyond the limit.
(push)
(assert (and tracked-consumed same-generation all-bytes-valid
             (= count 1) (<= count (- cap (- next ack)))
             (> (+ next count) limit)))
(check-sat)
(pop)
; Mutant: omit the live check and a previously consumed handle is consumed twice.
(push)
(assert (and (= event 0) tracked (not live)
             (not (invariant floor ack sent next (+ consumed 1) false))))
(check-sat)
(pop)
