; A reference induction for one arbitrary folded key in a finite inventory.
; `seen` is the membership bit in the accepted folded-key set, `count`
; counts occurrences of the watched key in the scanned prefix.
; Assumes deterministic ASCII folding, immutable input and atomic insert.
(set-logic QF_LIA)
(declare-const n Int)
(declare-const count Int)
(declare-const seen Bool)
(declare-const live Bool)
(declare-const hit Bool)
(declare-const duplicateOther Bool)
(declare-const finished Bool)
(define-fun inv ((n Int) (c Int) (s Bool) (l Bool)) Bool
  (and (<= 0 c) (<= c n) (= s (> c 0)) (=> l (<= c 1))))
(define-fun nextCount () Int (+ count (ite hit 1 0)))
(define-fun nextSeen () Bool (or seen hit))
(define-fun nextLive () Bool (and live (not (and seen hit)) (not duplicateOther)))
(define-fun mayParse () Bool (and live finished))
; Empty prefix, induction, no duplicate on an admitted full inventory.
(push) (assert (not (inv 0 0 false true))) (check-sat) (pop)
(push) (assert (inv n count seen live))
       (assert (not (inv (+ n 1) nextCount nextSeen nextLive))) (check-sat) (pop)
(push) (assert (inv n count seen live)) (assert mayParse) (assert (> count 1)) (check-sat) (pop)
; Denial is monotone and parsing is impossible before the full scan.
(push) (assert (not live)) (assert nextLive) (check-sat) (pop)
(push) (assert (not finished)) (assert mayParse) (check-sat) (pop)
; Positive reachable abstract states, including large inventories.
(push) (assert (inv n count seen live)) (assert mayParse) (assert (= count 1)) (assert (> n 1000000)) (check-sat) (pop)
; Mutations: skip duplicate check, drop previous denial, parse eagerly.
(push) (assert (inv n count seen live)) (assert live) (assert seen) (assert hit)
       (assert (not (inv (+ n 1) nextCount nextSeen live))) (check-sat) (pop)
(push) (assert (inv n count seen live)) (assert (not live)) (assert (> count 1)) (assert (not hit))
       (assert (not (inv (+ n 1) nextCount nextSeen true))) (check-sat) (pop)
(push) (assert live) (assert (not finished)) (check-sat) (pop)
