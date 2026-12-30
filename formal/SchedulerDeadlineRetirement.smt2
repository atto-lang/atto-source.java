; Two-operation reference model: wall-deadline claim vs clean retirement.
; Assumes one shared gate and physical quiescence; no other terminal winner.
; Not a proof of JVM memory ordering or the full scheduler implementation.
(set-logic QF_LIA)
(set-option :timeout 10000)
; NEW=0, QUEUED=1, RUNNING=2, WAITING=3 (deadline starts nonterminal).
(declare-const phase Int)
(declare-const cleanupAware Bool)
(declare-const queuedInitial Bool)
(declare-const queuedPresent Bool)
(declare-const injected Bool)
(declare-const deadlineFirst Bool)
(assert (and (<= 0 phase) (<= phase 3)))
(define-fun live () Bool
  (and cleanupAware (or (= phase 2) (= phase 3)
    (and (= phase 1) (or (not queuedPresent) (not queuedInitial))))))
; State transitions: deadline publishes terminal and latch together; retirement
; sees a snapshot of those flags. Both are initially false.
(define-fun terminalAtRetire () Bool deadlineFirst)
(define-fun latchAtRetire () Bool (ite deadlineFirst live false))
(define-fun cleanGated () Bool (and terminalAtRetire (not latchAtRetire)))
; Safety for both serialization orders and every admitted predeadline phase.
(push)
(assert (and live cleanGated))
(check-sat)
(pop)
; Nonvacuity: an initial queued task may retire cleanly after deadline.
(push)
(assert (and (= phase 1) cleanupAware queuedPresent queuedInitial cleanGated))
(check-sat)
(pop)
; Retirement cannot admit clean reclamation before terminal publication.
(push)
(assert (and (not deadlineFirst) cleanGated))
(check-sat)
(pop)
; Legacy mutant: classify only after cancellation was injected.
(define-fun legacyLatch () Bool (and deadlineFirst cleanupAware injected))
(push)
(assert (and (= phase 3) live terminalAtRetire (not legacyLatch) (not injected)))
(check-sat)
(pop)
; Split publication mutant: claim terminal, then retire, then latch quarantine.
(declare-const retireBetweenClaimAndLatch Bool)
(define-fun splitLatch () Bool (and deadlineFirst live (not retireBetweenClaimAndLatch)))
(push)
(assert (and live terminalAtRetire (not splitLatch) retireBetweenClaimAndLatch))
(check-sat)
(pop)
; Missing queued-resume record must not be mistaken for initial work.
(push)
(assert (and cleanupAware (= phase 1) (not queuedPresent) cleanGated))
(check-sat)
(pop)
