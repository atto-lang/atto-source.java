; Abstract single-loan safety, arbitrary root IDs and mathematical epochs.
; Not a proof of Java implementation, finite counter overflow or concurrent loans.
(set-logic QF_AUFLIA)
(set-option :timeout 10000)
(declare-const live (Array Int Bool))
(declare-const root Int) ; -1 denotes idle
(declare-const epoch Int)
(declare-const target Int)
(declare-const ticket Int)
(declare-const op Int) ; 0 begin, 1 move, 2 end, 3 read, 4 suspend
(define-fun invariant ((l (Array Int Bool)) (r Int) (e Int)) Bool
  (and (>= e 0) (>= r (- 1))
       (=> (>= r 0) (and (> e 0) (select l r)))))
(define-fun admitted () Bool
  (or (and (= op 0) (= root (- 1)) (>= target 0) (select live target))
      (and (= op 1) (>= target 0) (select live target) (not (= root target)))
      (and (= op 2) (>= root 0) (= target root) (= ticket epoch) (select live target))
      (and (= op 3) (>= root 0) (= target root) (= ticket epoch) (select live target))
      (and (= op 4) (= root (- 1)))))
(define-fun next-live () (Array Int Bool)
  (ite (= op 1) (store live target false) live))
(define-fun next-root () Int
  (ite (= op 0) target (ite (= op 2) (- 1) root)))
(define-fun next-epoch () Int (ite (= op 0) (+ epoch 1) epoch))
(push)
(assert (= root (- 1))) (assert (= epoch 0))
(assert (not (invariant live root epoch)))
(check-sat) ; UNSAT: initial state
(pop)
(assert (invariant live root epoch))
(push)
(assert admitted) (assert (not (invariant next-live next-root next-epoch)))
(check-sat) ; UNSAT: inductive step
(pop)
(push)
(assert admitted) (assert (or (= op 2) (= op 3)))
(assert (or (not (= target root)) (not (= ticket epoch)) (not (select live target))))
(check-sat) ; UNSAT: authorized reads and releases preserve identity and liveness
(pop)
(push)
(assert admitted) (assert (>= root 0))
(assert (or (= op 4) (and (= op 1) (= target root)) (= op 5) (= op 6)))
(check-sat) ; UNSAT: active loan forbids suspend, root move, take, escape
(pop)
(push)
(assert admitted) (assert (or (< next-epoch epoch) (and (= op 0) (<= next-epoch epoch))))
(check-sat) ; UNSAT: epoch never decreases and issuance strictly increases
(pop)
; Old non-reused ticket cannot read after the next issuance, including same-root reuse.
(push)
(assert admitted) (assert (= op 0)) (assert (<= ticket epoch))
(assert (= ticket next-epoch))
(check-sat) ; UNSAT
(pop)
; Negative controls: valid begin, read, and deliberately weakened policies.
(push)
(assert admitted) (assert (= op 0))
(check-sat) ; SAT
(pop)
(push)
(assert admitted) (assert (= op 3))
(check-sat) ; SAT
(pop)
(push)
(assert (>= root 0)) (assert (= target root))
(assert (not (invariant (store live target false) root epoch)))
(check-sat) ; SAT: removing move guard breaks invariant
(pop)
(push)
(assert (>= root 0)) (assert (= target root)) (assert (< ticket epoch))
(check-sat) ; SAT: omitting epoch equality admits stale ticket
(pop)
(push)
(assert (>= root 0)) (assert (>= target 0)) (assert (not (= target root)))
(assert (select live target)) (assert (= ticket epoch))
(check-sat) ; SAT: omitting root equality admits foreign root
(pop)
; Authenticated release is possible, and unauthenticated release has a stale-token witness.
(push)
(assert admitted) (assert (= op 2))
(assert (= next-root (- 1))) (assert (= next-epoch epoch))
(check-sat) ; SAT
(pop)
(push)
(assert (= op 2)) (assert (>= root 0)) (assert (= target root))
(assert (>= ticket 0)) (assert (< ticket epoch)) (assert (not admitted))
(assert (= next-root (- 1)))
(check-sat) ; SAT: the unguarded release mutation would consume the current lease
(pop)
