; Sequential mark_sent/acknowledge reference contract for ReplayWindow.
; Generation equality is not transport authentication; this is not a compiler or concurrency proof.
(set-logic QF_LIA)
(declare-const cap Int)
(declare-const floor Int)
(declare-const next Int)
(declare-const sent Int)
(declare-const ack Int)
(declare-const generation Int)
(declare-const request Int)
(declare-const endpoint Int)
(define-fun inv ((s Int) (a Int)) Bool
  (and (<= 1 cap) (<= cap 2097152) (<= 1 generation)
       (<= 0 floor) (<= floor a) (<= a s) (<= s next)
       (<= next 2147483647) (<= (- next floor) cap)))
(assert (inv sent ack))
(define-fun sendOK ((s Int)) Bool
  (and (= request generation) (<= s endpoint) (<= endpoint next)))
(define-fun ackOK ((s Int) (a Int)) Bool
  (and (= request generation) (<= a endpoint) (<= endpoint s)))
(define-fun S () Int (ite (sendOK sent) endpoint sent))
(define-fun A () Int (ite (ackOK sent ack) endpoint ack))
(define-fun AS () Int (ite (ackOK S ack) endpoint ack))
(define-fun credit ((a Int)) Int (- cap (- next a)))
; Stale generation leaves both counters unchanged and rejects both operations.
(push)
(assert (and (distinct request generation) (or (sendOK sent) (ackOK sent ack) (distinct S sent) (distinct A ack))))
(check-sat)
(pop)
; Accepted or rejected send/ACK compositions preserve all metadata bounds.
(push)
(assert (or (not (inv S ack)) (not (inv sent A)) (not (inv S AS))))
(check-sat)
(pop)
; ACK cannot move backward, nor change credit by anything but its advance.
(push)
(assert (or (< A ack) (distinct (- (credit A) (credit ack)) (- A ack)) (< (credit A) 0) (> (credit A) cap)))
(check-sat)
(pop)
; Rejected endpoints have no effect on the appropriate counter.
(push)
(assert (or (and (not (sendOK sent)) (distinct S sent)) (and (not (ackOK sent ack)) (distinct A ack))))
(check-sat)
(pop)
; Same-generation duplicates succeed but do not move the relevant counter.
(push)
(assert (and (= request generation) (or (and (= endpoint sent) (or (not (sendOK sent)) (distinct S sent))) (and (= endpoint ack) (or (not (ackOK sent ack)) (distinct A ack))))))
(check-sat)
(pop)
; An endpoint not yet sent must not be acknowledged before send admission.
(push)
(assert (and (> endpoint sent) (or (ackOK sent ack) (distinct A ack))))
(check-sat)
(pop)
; Once a valid send is admitted, the same endpoint can be acknowledged.
(push)
(assert (and (sendOK sent) (or (not (ackOK S ack)) (distinct AS endpoint))))
(check-sat)
(pop)
; Reachable ordered send/ACK with positive credit release.
(push)
(assert (and (= request generation) (> endpoint sent) (<= endpoint next) (sendOK sent) (not (ackOK sent ack)) (ackOK S ack) (> (credit AS) (credit ack))))
(check-sat)
(pop)
; Mutation: no generation gate admits a stale advancing acknowledgement.
(push)
(assert (and (distinct request generation) (< ack endpoint) (<= endpoint sent)))
(check-sat)
(pop)
; Mutation: allowing ACK up to produced instead of sent breaks ordering.
(push)
(assert (and (= request generation) (> endpoint sent) (<= endpoint next) (not (inv sent endpoint))))
(check-sat)
(pop)
; Mutation: no lower endpoint bound permits credit regression.
(push)
(assert (and (= request generation) (<= 0 endpoint) (< endpoint ack) (<= endpoint sent) (< (credit endpoint) (credit ack))))
(check-sat)
(pop)
