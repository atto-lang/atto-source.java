; Abstract strict select scalar width admission, not Java implementation proof.
; Width 0 = unknown; 1..18 = distinguishable exact numeric spellings.
; Payload proof is present only when transport ingress and carrier identity
; establish the original source width. Annotation is not independent evidence.
(set-logic QF_LIA)
(declare-const carrier Int)
(declare-const payload Int)
(declare-const annotation Int)
(declare-const target Int)
(declare-const outer Int)
(declare-const ingress Bool)
(assert (and (<= 0 carrier) (<= carrier 18) (<= 0 payload) (<= payload 18)
 (<= 0 annotation) (<= annotation 18) (<= 1 target) (<= target 18)
 (<= 0 outer) (<= outer 18)))
(define-fun certified () Bool (and ingress (> carrier 0) (= carrier payload)))
(define-fun compatible () Bool (or (= annotation 0) (= annotation carrier)))
(define-fun binding () Int (ite (and certified compatible) carrier 0))
(define-fun returnOK () Bool (= binding target))
; Accepted return preserves actual payload width.
(push)(assert (and returnOK (distinct payload target)))(check-sat)(pop)
; Unknown carrier cannot manufacture proof.
(push)(assert (and (= carrier 0) returnOK))(check-sat)(pop)
; Annotation cannot change exact numeric width.
(push)(assert (and (> annotation 0) (distinct annotation carrier) returnOK))(check-sat)(pop)
; Unverified ingress cannot become a certified binding.
(push)(assert (and (not ingress) returnOK))(check-sat)(pop)
; Lexically shadowed outer evidence is not a substitute.
(push)(assert (and (= binding 0) (= outer target) returnOK))(check-sat)(pop)
; Matching proven carrier with no annotation is admitted.
(push)(assert (and ingress (= carrier payload) (= payload target) (= annotation 0) (not returnOK)))(check-sat)(pop)
; Positive reachability: explicitly typed binding with equal widths.
(push)(assert (and ingress (= carrier payload) (= carrier annotation) returnOK))(check-sat)(pop)
; Mutation: trust annotation alone, despite mismatched payload.
(push)(assert (and (= annotation target) (distinct payload target) (not returnOK)))(check-sat)(pop)
; Mutation: trust carrier declaration without checking ingress.
(push)(assert (and (not ingress) (= carrier target) (distinct payload target) (not returnOK)))(check-sat)(pop)
; Mutation: fall through to same-named outer source witness.
(push)(assert (and (= binding 0) (= outer target) (distinct payload target)))(check-sat)(pop)
