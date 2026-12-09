; Fixed pending-node identity and rank assignment. Each bit of good denotes
; an edge whose endpoint ranks strictly decrease. 256 arbitrary edge bits.
; Chunk-wise application extends to any finite edge inventory.
(set-logic QF_BV)
(declare-const old (_ BitVec 256))
(declare-const next (_ BitVec 256))
(declare-const good (_ BitVec 256))
(define-fun zero () (_ BitVec 256) (_ bv0 256))
(define-fun old-valid () Bool (= (bvand old (bvnot good)) zero))
(define-fun full-valid () Bool (= (bvand next (bvnot good)) zero))
(define-fun delta-valid () Bool (= (bvand (bvand next (bvnot old)) (bvnot good)) zero))
; Under old validity, added-edge checking is exactly full-edge checking.
(push)
(assert (and old-valid (xor full-valid delta-valid)))
(check-sat)
(pop)
; Deletion-only edits need no rank inequalities checked again.
(push)
(assert (and old-valid (= (bvand next (bvnot old)) zero) (not full-valid)))
(check-sat)
(pop)
; Without old validity, delta checks alone can accept an invalid graph.
(push)
(assert (and (not old-valid) delta-valid (not full-valid)))
(check-sat)
(pop)
; Checking only old edges misses an invalid insertion.
(push)
(assert (and old-valid (not delta-valid) (not full-valid)))
(check-sat)
(pop)
; Valid insertion and deletion in the same edit can coexist.
(push)
(assert (and old-valid delta-valid (not (= (bvand next (bvnot old)) zero)) (not (= (bvand old (bvnot next)) zero))))
(check-sat)
(pop)
