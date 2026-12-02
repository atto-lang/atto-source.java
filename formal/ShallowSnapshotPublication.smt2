; Abstract publication/close race for one child generation of a shallow snapshot.
; Assumes serialized domain monitor, preflight certificates, identity deduplication.
; No Java memory-model, graph traversal, guest ownership or implementation refinement claim.
(set-logic QF_LIA)
(declare-const parentOpen Bool)
(declare-const closeFirst Bool)
(declare-const preflight Bool)
(declare-const reachesA Bool)
(declare-const reachesB Bool)
(declare-const parentA Bool)
(declare-const parentB Bool)
(declare-const otherA Int)
(declare-const otherB Int)
(declare-const otherChildren Int)
(define-fun cap () Int 65536)
(define-fun bit ((x Bool)) Int (ite x 1 0))
(define-fun liveParent () Bool (and parentOpen (not closeFirst)))
(define-fun beforeA () Int (+ otherA (bit (and liveParent parentA))))
(define-fun beforeB () Int (+ otherB (bit (and liveParent parentB))))
(assert (and (<= 0 otherA) (<= 0 otherB) (<= 0 otherChildren)
 (<= (+ otherA (bit (and parentOpen parentA))) cap)
 (<= (+ otherB (bit (and parentOpen parentB))) cap)
 (<= otherChildren cap)))
(define-fun admit () Bool (and liveParent preflight (< otherChildren cap)
 (or (not reachesA) (< beforeA cap)) (or (not reachesB) (< beforeB cap))))
(define-fun afterA () Int (+ beforeA (bit (and admit reachesA))))
(define-fun afterB () Int (+ beforeB (bit (and admit reachesB))))
(define-fun afterChildren () Int (+ otherChildren (bit admit)))
; No partially admitted generation or saturated counter overflow.
(push)(assert (or (> afterA cap) (> afterB cap) (> afterChildren cap)))(check-sat)(pop)
(push)(assert (and (not admit) (or (distinct afterA beforeA) (distinct afterB beforeB) (distinct afterChildren otherChildren))))(check-sat)(pop)
; Closing the parent first forbids successor publication.
(push)(assert (and closeFirst admit))(check-sat)(pop)
; All retained descendants gain their own independent membership on success.
(push)(assert (and admit (or (and reachesA (distinct afterA (+ beforeA 1))) (and reachesB (distinct afterB (+ beforeB 1))))))(check-sat)(pop)
; Close parent after publication; surviving child leases cannot be consumed.
(define-fun settledA () Int (- afterA (bit (and liveParent parentA))))
(define-fun settledB () Int (- afterB (bit (and liveParent parentB))))
(push)(assert (and admit reachesA (< settledA 1)))(check-sat)(pop)
(push)(assert (and admit reachesB (< settledB 1)))(check-sat)(pop)
; Closing the child restores exactly external memberships, even after parent close.
(push)(assert (distinct (- settledA (bit (and admit reachesA))) otherA))(check-sat)(pop)
(push)(assert (distinct (- settledB (bit (and admit reachesB))) otherB))(check-sat)(pop)
; Reachability and mutation controls.
(push)(assert (and admit reachesA reachesB parentA parentB))(check-sat)(pop)
(push)(assert (and closeFirst parentOpen preflight reachesA (< beforeA cap) (< otherChildren cap)))(check-sat)(pop)
(push)(assert (and liveParent preflight reachesA (= beforeA cap) (> (+ beforeA 1) cap) (not admit)))(check-sat)(pop)
; Reusing rather than acquiring parent membership leaves the child unprotected.
(push)(assert (and admit reachesA parentA (= otherA 0) (= (- beforeA 1) 0)))(check-sat)(pop)
