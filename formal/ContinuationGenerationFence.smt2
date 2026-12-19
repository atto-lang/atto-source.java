; Abstract reusable continuation slot: finite nonwrapping generation and owner identity.
; Atomic transitions are assumed; this is not a backend implementation or liveness proof.
(set-logic QF_LIA)
(declare-const generation Int)
(declare-const limit Int)
(declare-const owner Int)
(declare-const token-generation Int)
(declare-const token-owner Int)
(declare-const phase Int)
(declare-const op Int)
; phase 0 vacant, 1 published, 2 WAKE won, 3 STOP won, 4 retired.
; op 0 publish/reuse, 1 wake, 2 stop, 3 retire.
(assert (and (<= 1 limit) (<= 0 generation limit) (<= 0 phase 4)))
(define-fun identity () Bool (and (= owner token-owner) (= generation token-generation)))
(define-fun publish () Bool (and (= op 0) (or (= phase 0) (= phase 4)) (< generation limit)))
(define-fun claim () Bool (and (or (= op 1) (= op 2)) (= phase 1) identity))
(define-fun retire () Bool (and (= op 3) (or (= phase 2) (= phase 3)) identity))
(define-fun next-generation () Int (ite publish (+ generation 1) generation))
(define-fun next-phase () Int (ite publish 1 (ite claim (ite (= op 1) 2 3) (ite retire 4 phase))))
; Safety: range, generation monotonicity, stale/foreign denial, exclusive claim,
; exhaustion, retirement authority, and denied operation stuttering.
(push) (assert (not (<= 0 next-generation limit))) (check-sat) (pop)
(push) (assert (< next-generation generation)) (check-sat) (pop)
(push) (assert claim) (assert (distinct generation token-generation)) (check-sat) (pop)
(push) (assert claim) (assert (distinct owner token-owner)) (check-sat) (pop)
(push) (assert (or (= phase 2) (= phase 3))) (assert claim) (check-sat) (pop)
(push) (assert (= generation limit)) (assert publish) (check-sat) (pop)
(push) (assert retire) (assert (not identity)) (check-sat) (pop)
(push) (assert (not (or publish claim retire))) (assert (or (distinct next-generation generation) (distinct next-phase phase))) (check-sat) (pop)
; A token from the previous incarnation cannot match the new published generation.
(push) (assert publish) (assert (= token-generation generation)) (assert (= token-generation next-generation)) (check-sat) (pop)
; Nonvacuity for both winners, retirement, reuse and exhausted denial.
(push) (assert claim) (assert (= op 1)) (check-sat) (pop)
(push) (assert claim) (assert (= op 2)) (check-sat) (pop)
(push) (assert retire) (check-sat) (pop)
(push) (assert publish) (assert (= phase 4)) (check-sat) (pop)
(push) (assert (= phase 4)) (assert (= generation limit)) (assert (= op 0)) (assert (not publish)) (check-sat) (pop)
; Explicit differential mutations.
(define-fun stale-mutant () Bool (and (or (= op 1) (= op 2)) (= phase 1) (= owner token-owner)))
(define-fun foreign-mutant () Bool (and (or (= op 1) (= op 2)) (= phase 1) (= generation token-generation)))
(define-fun double-claim-mutant () Bool (and (or (= op 1) (= op 2)) (or (= phase 1) (= phase 2) (= phase 3)) identity))
(define-fun wrap-mutant () Bool (and (= op 0) (or (= phase 0) (= phase 4))))
(define-fun retire-mutant () Bool (and (= op 3) (or (= phase 2) (= phase 3))))
(push) (assert stale-mutant) (assert (not claim)) (check-sat) (pop)
(push) (assert foreign-mutant) (assert (not claim)) (check-sat) (pop)
(push) (assert double-claim-mutant) (assert (not claim)) (check-sat) (pop)
(push) (assert wrap-mutant) (assert (not publish)) (assert (= generation limit)) (check-sat) (pop)
(push) (assert retire-mutant) (assert (not retire)) (check-sat) (pop)
