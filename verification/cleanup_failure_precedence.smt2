; CleanupFailurePrecedence.merge selection contract.
; Fold up to four ordered failures. The first failure is the initial primary;
; a later fatal replaces an ordinary primary; later failures are suppressed.
(set-logic QF_BV)
(declare-const n (_ BitVec 3))
(declare-const fatal0 Bool)
(declare-const fatal1 Bool)
(declare-const fatal2 Bool)
(declare-const fatal3 Bool)
(assert (and (bvuge n #b001) (bvule n #b100)))
(define-fun active1 () Bool (bvult #b001 n))
(define-fun active2 () Bool (bvult #b010 n))
(define-fun active3 () Bool (bvult #b011 n))
; Actual fold state, matching CleanupFailurePrecedence.merge.
(define-fun primary0 () (_ BitVec 2) #b00)
(define-fun fatalSeen0 () Bool fatal0)
(define-fun primary1 () (_ BitVec 2)
  (ite (and active1 fatal1 (not fatalSeen0)) #b01 primary0))
(define-fun fatalSeen1 () Bool (or fatalSeen0 (and active1 fatal1)))
(define-fun primary2 () (_ BitVec 2)
  (ite (and active2 fatal2 (not fatalSeen1)) #b10 primary1))
(define-fun fatalSeen2 () Bool (or fatalSeen1 (and active2 fatal2)))
(define-fun primary3 () (_ BitVec 2)
  (ite (and active3 fatal3 (not fatalSeen2)) #b11 primary2))
(define-fun selected () (_ BitVec 2) primary3)
; Independent specification: earliest active fatal or first failure.
(define-fun expected () (_ BitVec 2)
  (ite fatal0 #b00
   (ite (and active1 fatal1) #b01
    (ite (and active2 fatal2) #b10
     (ite (and active3 fatal3) #b11 #b00)))))
; Fold matches the independent specification.
(push)
(assert (distinct selected expected))
(check-sat)
(pop)
; The selected primary always belongs to the active failure prefix.
(push)
(assert (not (bvult ((_ zero_extend 1) selected) n)))
(check-sat)
(pop)
; Primary plus all non-primary failures conserves the active identity set.
(define-fun activeMask () (_ BitVec 4)
  (ite (= n #b001) #b0001
   (ite (= n #b010) #b0011
    (ite (= n #b011) #b0111 #b1111))))
(define-fun primaryMask () (_ BitVec 4)
  (bvshl #b0001 ((_ zero_extend 2) selected)))
(define-fun suppressedMask () (_ BitVec 4)
  (bvand activeMask (bvnot primaryMask)))
(push)
(assert (distinct (bvor primaryMask suppressedMask) activeMask))
(check-sat)
(pop)
; Primary and suppressed identities are disjoint.
(push)
(assert (not (= (bvand primaryMask suppressedMask) #b0000)))
(check-sat)
(pop)
; Counterexample control: retaining the first ordinary exception hides a later fatal.
(push)
(assert (= n #b010))
(assert (not fatal0))
(assert fatal1)
(assert (distinct #b00 expected))
(check-sat)
(pop)
; Counterexample control: when all failures are ordinary, first remains primary.
(push)
(assert (= n #b100))
(assert (not fatal0))
(assert (not fatal1))
(assert (not fatal2))
(assert (not fatal3))
(assert (= expected #b00))
(check-sat)
(pop)
