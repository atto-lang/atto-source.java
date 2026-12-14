; Abstract reference model of the synchronized, single-slot controller in
; ActorBoundSlotSettlementTest.java (blob cf77052856ebb7f9345061f95ff890e6c2783dad).
; Does not prove Java monitor implementation, ActorRuntime clean retirement,
; liveness, or compiler correspondence. clean denotes a trusted claim result.
(set-logic QF_LIA)
(declare-const phase Int)
(declare-const g Int)
(declare-const ticket Int)
(declare-const other Int)
(declare-const clean Bool)
(declare-const op Int)
; 0 FREE, 1 RESERVED, 2 LIVE, 3 RETIRING.
; Operations: 0 reserve, 1 bind, 2 begin retirement, 3 settle.
(define-fun inv () Bool (and (<= 0 phase) (<= phase 3) (<= 0 g) (<= g 65535) (<= 0 other) (<= other 63) (=> (not (= phase 0)) (> g 0))))
(define-fun reserve () Bool (and (= op 0) (= phase 0) (< g 65535)))
(define-fun bind () Bool (and (= op 1) (= phase 1) (= ticket g)))
(define-fun retire () Bool (and (= op 2) (= phase 2) (= ticket g)))
(define-fun settle () Bool (and (= op 3) (= phase 3) (= ticket g) clean))
(define-fun next () Int (ite reserve 1 (ite bind 2 (ite retire 3 (ite settle 0 phase)))))
(define-fun gn () Int (ite reserve (+ g 1) g))
(define-fun occupied () Int (+ other (ite (= phase 0) 0 1)))
(define-fun occupiedNext () Int (+ other (ite (= next 0) 0 1)))
(assert inv)
(assert (and (<= 0 op) (<= op 3)))
; State and generation invariants preserved.
(push)
(assert (not (and (<= 0 next) (<= next 3) (<= 0 gn) (<= gn 65535) (=> (not (= next 0)) (> gn 0)))))
(check-sat)
(pop)
; Capacity cannot underflow or overflow.
(push)
(assert (not (and (<= 0 occupiedNext) (<= occupiedNext 64))))
(check-sat)
(pop)
; Accounting changes iff a reserve or successful settlement occurs.
(push)
(assert (not (= occupiedNext (+ occupied (ite reserve 1 0) (ite settle (- 1) 0)))))
(check-sat)
(pop)
; No generation rollback, and no wrap at the maximum.
(push)
(assert (or (< gn g) (and (= g 65535) reserve)))
(check-sat)
(pop)
; No stale ticket can bind, retire, or settle.
(push)
(assert (and (not (= ticket g)) (or bind retire settle)))
(check-sat)
(pop)
; Failed cleanup preserves retiring occupancy.
(push)
(assert (and (= phase 3) (= op 3) (not clean) (or (not (= next 3)) (not (= occupiedNext occupied)))))
(check-sat)
(pop)
; Two serialized settle calls on the same ticket cannot both release.
(push)
(assert settle)
(assert (and (= next 3) (= ticket gn) clean))
(check-sat)
(pop)
; After release and reuse, the earlier generation is not current.
(push)
(assert (and settle (< gn 65535)))
(assert (= ticket (+ gn 1)))
(check-sat)
(pop)
; Nonvacuity: clean retirement really releases one occupied slot.
(push)
(assert (and settle (= occupiedNext (- occupied 1))))
(check-sat)
(pop)
; Nonvacuity: a full table with a failed cleanup remains full.
(push)
(assert (and (= other 63) (= phase 3) (= op 3) (= ticket g) (not clean) (= occupiedNext 64)))
(check-sat)
(pop)
; Mutation control: a policy ignoring clean would release on failed cleanup.
(push)
(assert (and (= phase 3) (= op 3) (= ticket g) (not clean) (not settle)))
(check-sat)
(pop)
