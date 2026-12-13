; Unbounded mathematical reader count; aggregate abstraction, not Java refinement.
(set-logic QF_LIA)
(declare-const r Int)
(declare-const w Bool)
(declare-const stop Bool)
(declare-const quiet Bool)
(declare-const freed Bool)
(declare-const v Int)
(declare-const rn Int)
(declare-const wn Bool)
(declare-const stopn Bool)
(declare-const quietn Bool)
(declare-const freedn Bool)
(declare-const vn Int)
(declare-const op Int)
(define-fun inv ((a Int) (b Bool) (s Bool) (q Bool) (f Bool) (x Int)) Bool
  (and (>= a 0) (=> b (= a 0)) (=> q s)
       (= f (and s q (= a 0) (not b))) (= x 7)))
(define-fun init () Bool
  (and (= r 0) (not w) (not stop) (not quiet) (not freed) (= v 7)))
; Each step is atomic; release assumes a valid distinct outstanding ticket.
; Reads/writes use mathematical aggregate counts, without owner/epoch refinement.
(define-fun step () Bool
  (and (<= 0 op) (<= op 6)
       (=> (= op 0) (and (not stop) (not w) (= rn (+ r 1)) (= wn w)))
       (=> (= op 1) (and (not stop) (not w) (= r 0) (= rn r) wn))
       (=> (= op 2) (and (> r 0) (= rn (- r 1)) (= wn w)))
       (=> (= op 3) (and w (= rn r) (not wn)))
       (=> (>= op 4) (and (= rn r) (= wn w)))
       (= stopn (or stop (= op 4) (= op 5)))
       (= quietn (or quiet (= op 5)))
       (= freedn (and stopn quietn (= rn 0) (not wn)))
       (= vn v)))
; Initiation and consecution over arbitrary mathematical reader counts.
(push)(assert init)(assert (not (inv r w stop quiet freed v)))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (not (inv rn wn stopn quietn freedn vn)))(check-sat)(pop)
; STOP and reclamation monotonic, no admission after STOP, immutable value.
(push)(assert (inv r w stop quiet freed v))(assert step)(assert stop)(assert (not stopn))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert freed)(assert (not freedn))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert stop)(assert (or (= op 0) (= op 1)))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (distinct vn v))(check-sat)(pop)
; Nonvacuity: each transition class has a model.
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (= op 0))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (= op 1))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (= op 2))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (= op 3))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (= op 4))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (= op 5))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert step)(assert (= op 6))(check-sat)(pop)
; Deliberately unsafe mutations: overlapping writer, early free, immutable rewrite.
(push)(assert (inv r w stop quiet freed v))(assert (> r 0))(assert (not stop))(assert (not (inv r true stop quiet freed v)))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert stop)(assert (not quiet))(assert (not (inv r w stop quiet true v)))(check-sat)(pop)
(push)(assert (inv r w stop quiet freed v))(assert (not (inv r w stop quiet freed (+ v 1))))(check-sat)(pop)
