; Sequential reference transition model, not a Java memory-model proof.
; Actions 0=completed backedge, 1=begin dispatch, 2=check,
; 3=record actual cooperation, 4=observe no-yield exit.
(set-logic QF_LIA)
(declare-const action Int)
(declare-const phase Int)
(declare-const count Int)
(declare-const cap Int)
(declare-const due Bool)
(declare-const pending Bool)
(declare-const acknowledged Bool)
(declare-const watchdog Bool)
(declare-const elapsed Bool)
(assert (and (<= 0 action) (<= action 4) (<= 0 phase) (< phase 128)
             (<= 0 count) (<= count 9223372036854775807)
             (<= 128 cap) (<= cap 65536) (=> due (= phase 0))))
(define-fun requested () Bool (and due (or pending watchdog (>= count cap) elapsed)))
(define-fun next-phase () Int (ite (= action 0) (ite (= phase 127) 0 (+ phase 1)) phase))
(define-fun next-count () Int (ite (= action 1) 0 (ite (and (= action 0) (< count 9223372036854775807)) (+ count 1) count)))
(define-fun next-due () Bool (ite (= action 0) (= next-phase 0) (ite (or (= action 1) (= action 2) (= action 3)) false due)))
(define-fun next-pending () Bool (ite (= action 3) false (or pending (and (= action 1) (not acknowledged) (>= count cap)) (and (= action 2) requested))))
(define-fun next-ack () Bool (ite (= action 1) false (ite (= action 3) true acknowledged)))
(define-fun exit-request () Bool (or pending (and (not acknowledged) (>= count cap))))
; Inductive ticket invariant and exact charge bound.
(push)(assert (or (< next-phase 0) (>= next-phase 128) (and next-due (distinct next-phase 0)) (< next-count 0) (> next-count 9223372036854775807)))(check-sat)(pop)
; No second check may consume the same ticket.
(push)(assert (and (= action 2) next-due))(check-sat)(pop)
; Off-cycle check neither requests nor creates a new pending handoff.
(push)(assert (and (= action 2) (not due) (or requested (distinct next-pending pending))))(check-sat)(pop)
; Pending request survives every modeled transition except actual cooperation.
(push)(assert (and pending (distinct action 3) (not next-pending)))(check-sat)(pop)
; Begin dispatch preserves phase, clears ticket/count/acknowledgment.
(push)(assert (and (= action 1) (or (distinct phase next-phase) next-due (distinct next-count 0) next-ack)))(check-sat)(pop)
; Already acknowledged cooperation must not relatch the prior dispatch cap.
(push)(assert (and (= action 1) acknowledged (not pending) (>= count cap) next-pending))(check-sat)(pop)
; Actual cooperation clears ticket and pending and acknowledges handoff.
(push)(assert (and (= action 3) (or next-due next-pending (not next-ack))))(check-sat)(pop)
; No-yield observation is read-only and does not demand a fresh poll ticket.
(push)(assert (and (= action 4) (or (distinct next-phase phase) (distinct next-count count) (distinct next-due due) (distinct next-pending pending) (distinct next-ack acknowledged) (and pending (not exit-request)))))(check-sat)(pop)
; Positive control: watchdog can request at a valid ticket.
(push)(assert (and (= action 2) due watchdog (not pending) requested next-pending))(check-sat)(pop)
; Mutation: reset pending on new dispatch loses a latched request.
(push)(assert (and (= action 1) pending next-pending))(check-sat)(pop)
; Mutation: ignore acknowledged cooperation and relatch old cap.
(push)(assert (and (= action 1) acknowledged (not pending) (>= count cap) (not next-pending)))(check-sat)(pop)
; Mutation: keep due after a valid check, permitting repeat consumption.
(push)(assert (and (= action 2) due (not next-due)))(check-sat)(pop)
