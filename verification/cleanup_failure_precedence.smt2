; CleanupFailurePrecedence.merge selection contract.
; Four ordered cleanup failures; if any VM-fatal error exists, select the
; earliest fatal; otherwise preserve the earliest failure.
(set-logic QF_BV)
(declare-const n (_ BitVec 3))
(declare-const fatal0 Bool)
(declare-const fatal1 Bool)
(declare-const fatal2 Bool)
(declare-const fatal3 Bool)
(declare-const selected (_ BitVec 2))
(assert (and (bvuge n #b001) (bvule n #b100)))
(define-fun expected () (_ BitVec 2)
  (ite (and (bvult #b000 n) fatal0) #b00
   (ite (and (bvult #b001 n) fatal1) #b01
    (ite (and (bvult #b010 n) fatal2) #b10
     (ite (and (bvult #b011 n) fatal3) #b11 #b00)))))
; Universal selector correctness, for every 1..4-entry failure sequence.
(push)
(assert (distinct selected expected))
(check-sat)
(pop)
; Control: an implementation which keeps the first ordinary exception would
; be wrong when a later fatal is observed.
(push)
(assert (= n #b010))
(assert (not fatal0))
(assert fatal1)
(assert (= selected #b000))
(check-sat)
(pop)
; Control: when no fatal exists, first ordinary failure is the correct choice.
(push)
(assert (= n #b100))
(assert (not fatal0))
(assert (not fatal1))
(assert (not fatal2))
(assert (not fatal3))
(assert (= selected #b000))
(check-sat)
(pop)
