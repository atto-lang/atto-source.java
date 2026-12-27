; Two-slot abstract Java ledger. Atomic logical steps; external release modeled
; as separate transition. No JMM, scheduler, or implementation refinement proof.
(set-logic QF_LIA)
; phases: 0 idle, 1 ordinary queued, 2 cleanup queued, 3 running,
; 4 releasing, 5 failed release (quarantined).
(declare-const p Int)
(declare-const q Int)
(declare-const stopped Bool)
(declare-const sealed Bool)
(declare-const op Int)
(declare-const left Bool)
(define-fun queued ((x Int)) Bool (or (= x 1) (= x 2)))
(define-fun charge ((x Int)) Int (ite (= x 0) 0 1))
(define-fun failed ((a Int) (b Int)) Bool (or (= a 5) (= b 5)))
(define-fun retired ((a Int) (b Int) (s Bool)) Bool (and s (= a 0) (= b 0)))
(define-fun inv ((a Int) (b Int) (o Bool) (s Bool)) Bool
 (and (<= 0 a 5) (<= 0 b 5) (=> s o)))
(define-fun selected () Int (ite left p q))
(define-fun peer () Int (ite left q p))
; op: 0 ordinary admit, 1 cleanup admit, 2 run, 3 discard,
; 4 callback exit, 5 release success, 6 release failure, 7 ordinary stop, 8 final seal.
(define-fun admit () Bool
 (and (= selected 0) (not sealed) (not (failed p q))
      (or (and (= op 0) (not stopped)) (= op 1))))
(define-fun run () Bool (and (= op 2) (queued selected)))
(define-fun execute () Bool
 (and run (not sealed) (or (= selected 2) (and (not stopped) (not (failed p q))))))
(define-fun next () Int
 (ite admit (ite (= op 0) 1 2)
  (ite run (ite execute 3 4)
   (ite (or (and (= op 3) (queued selected)) (and (= op 4) (= selected 3))) 4
    (ite (and (= op 5) (= selected 4)) 0
     (ite (and (= op 6) (= selected 4)) 5 selected))))))
(define-fun p2 () Int (ite left next p))
(define-fun q2 () Int (ite left q next))
(define-fun stopped2 () Bool (or stopped (= op 7) (= op 8)))
(define-fun sealed2 () Bool (or sealed (= op 8)))
(assert (inv p q stopped sealed))
(assert (and (<= 0 op 8)))
; 1 initial; 2 invariant; 3 bounded credits; 4 local peer conservation.
(push) (assert (not (inv 0 0 false false))) (check-sat) (pop)
(push) (assert (not (inv p2 q2 stopped2 sealed2))) (check-sat) (pop)
(push) (assert (> (+ (charge p2) (charge q2)) 2)) (check-sat) (pop)
(push) (assert (distinct (ite left q2 p2) peer)) (check-sat) (pop)
; 5 shutdown does not erase receipts; 6 stopped ordinary work cannot execute.
(push) (assert (or (= op 7) (= op 8))) (assert (or (distinct p2 p) (distinct q2 q))) (check-sat) (pop)
(push) (assert (= selected 1)) (assert stopped) (assert execute) (check-sat) (pop)
; 7 final seal prohibits admission; 8 release failure never refunds credit.
(push) (assert sealed) (assert admit) (check-sat) (pop)
(push) (assert (= op 6)) (assert (= selected 4)) (assert (not (= next 5))) (check-sat) (pop)
; 9 quarantine is sticky; 10 quarantine denies further admission;
; 11 retirement impossible while any credit remains; 12 only success refunds.
(push) (assert (failed p q)) (assert (not (failed p2 q2))) (check-sat) (pop)
(push) (assert (failed p q)) (assert admit) (check-sat) (pop)
(push) (assert (retired p2 q2 sealed2)) (assert (> (+ (charge p2) (charge q2)) 0)) (check-sat) (pop)
(push) (assert (< (+ (charge p2) (charge q2)) (+ (charge p) (charge q)))) (assert (not (and (= op 5) (= selected 4)))) (check-sat) (pop)
; Feasible cleanup after ordinary STOP, and concrete counterexamples to two mutations.
(push) (assert stopped) (assert (not sealed)) (assert (= op 1)) (assert admit) (check-sat) (pop)
(push) (assert sealed) (assert (= op 6)) (assert (= selected 4)) (assert (= peer 0)) (assert (retired 0 peer sealed2)) (assert (not (retired p2 q2 sealed2))) (check-sat) (pop)
(push) (assert stopped) (assert (not sealed)) (assert (= selected 1)) (assert (= op 2)) (assert (not execute)) (assert run) (check-sat) (pop)
