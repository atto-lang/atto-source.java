; Abstract enum-case loan contract, not compiler/runtime refinement.
; Arbitrary nonnegative root IDs, mathematically unbounded epochs, one active loan.
(set-logic AUFLIA)
(declare-const live (Array Int Bool))
(declare-const active Int)
(declare-const epoch Int)
(declare-const live2 (Array Int Bool))
(declare-const active2 Int)
(declare-const epoch2 Int)
(declare-const root Int)
(declare-const token Int)
(declare-const op Int)
(define-fun inv ((l (Array Int Bool)) (a Int) (e Int)) Bool
  (and (>= e 0) (or (= a (- 1)) (and (>= a 0) (> e 0) (select l a)))))
(define-fun read-ok () Bool
  (and (>= active 0) (= root active) (= token epoch) (select live root)))
(define-fun unchanged () Bool
  (and (= live2 live) (= active2 active) (= epoch2 epoch)))
; 0 begin, 1 end, 2 move, 3 read, 4 suspend. Take/escape (5/6) denied.
(define-fun step () Bool
  (or (and (= op 0) (= active (- 1)) (>= root 0) (select live root)
           (= live2 live) (= active2 root) (= epoch2 (+ epoch 1)))
      (and (= op 1) (>= active 0) (= live2 live) (= active2 (- 1)) (= epoch2 epoch))
      (and (= op 2) (>= root 0) (select live root) (distinct active root)
           (= live2 (store live root false)) (= active2 active) (= epoch2 epoch))
      (and (= op 3) read-ok unchanged)
      (and (= op 4) (= active (- 1)) unchanged)))
; Initialization (any live-root set, no loan, epoch zero).
(push)
(assert (not (inv live (- 1) 0)))
(check-sat) ; UNSAT
(pop)
; Inductive preservation over every admitted action.
(push)
(assert (and (inv live active epoch) step (not (inv live2 active2 epoch2))))
(check-sat) ; UNSAT
(pop)
; Epoch monotonicity; each begin strictly increments, others preserve.
(push)
(assert (and (inv live active epoch) step
  (or (< epoch2 epoch) (and (= op 0) (<= epoch2 epoch))
      (and (distinct op 0) (distinct epoch2 epoch)))))
(check-sat) ; UNSAT
(pop)
; Root/epoch authentication and older-token exclusion on read.
(push)
(assert (and (inv live active epoch) step (= op 3)
  (or (distinct root active) (distinct token epoch) (not (select live root)))))
(check-sat) ; UNSAT
(pop)
; Borrowed root cannot move; active loan cannot suspend or escape/take.
(push)
(assert (and (inv live active epoch) step
  (or (and (= op 2) (= root active)) (and (= op 4) (>= active 0)) (= op 5) (= op 6))))
(check-sat) ; UNSAT
(pop)
; Nonvacuity: each of the five admitted action classes is satisfiable.
(push)
(assert (and (inv live active epoch) step (= op 0)))
(check-sat) ; SAT
(pop)
(push)
(assert (and (inv live active epoch) step (= op 1)))
(check-sat) ; SAT
(pop)
(push)
(assert (and (inv live active epoch) step (= op 2)))
(check-sat) ; SAT
(pop)
(push)
(assert (and (inv live active epoch) step (= op 3)))
(check-sat) ; SAT
(pop)
(push)
(assert (and (inv live active epoch) step (= op 4)))
(check-sat) ; SAT
(pop)
; Mutant: moving borrowed root violates invariant.
(push)
(assert (and (inv live active epoch) (>= active 0) (= root active)
  (= live2 (store live root false)) (= active2 active) (= epoch2 epoch)
  (not (inv live2 active2 epoch2))))
(check-sat) ; SAT
(pop)
; Mutant: removing token guard admits a stale token.
(push)
(assert (and (inv live active epoch) (>= active 0) (= root active)
  (select live root) (>= token 0) (< token epoch) (not read-ok)))
(check-sat) ; SAT
(pop)
; Mutant: removing suspend guard admits active loan suspension.
(push)
(assert (and (inv live active epoch) (>= active 0) unchanged))
(check-sat) ; SAT
(pop)
