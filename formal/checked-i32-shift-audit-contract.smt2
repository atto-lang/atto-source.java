; Abstract literal predecessor and branch-target policy; not a JVM verifier.
(set-logic QF_BV)
(declare-const count (_ BitVec 32))
(declare-const direct-target Bool)
(declare-const constant-predecessor Bool)
(define-fun accepted () Bool
  (and constant-predecessor (not direct-target)
       (bvuge count (_ bv1 32)) (bvule count (_ bv30 32))))
(push)(assert accepted)(assert (distinct count (bvand count #x0000001f)))(check-sat)(pop)
(push)(assert accepted)(assert direct-target)(check-sat)(pop)
(push)(assert accepted)(assert (not constant-predecessor))(check-sat)(pop)
(push)(assert accepted)(assert (= count (_ bv31 32)))(check-sat)(pop)
; Controls: omitted range guard, target guard and literal guard.
(push)(assert constant-predecessor)(assert (not direct-target))(assert (= count (_ bv32 32)))(assert (distinct count (bvand count #x0000001f)))(check-sat)(pop)
(push)(assert constant-predecessor)(assert direct-target)(assert (= count (_ bv1 32)))(check-sat)(pop)
(push)(assert (not constant-predecessor))(assert (not direct-target))(assert (= count (_ bv1 32)))(check-sat)(pop)
