; Abstract snapshot of mask state; not concurrent OS/actor refinement.
(set-logic QF_BV)
(declare-const mask (_ BitVec 1024))
(declare-const target (_ BitVec 1024))
(declare-const read-ok Bool)
(declare-const write-ok Bool)
(declare-const bind Bool)
; target denotes a valid nonzero singleton CPU bit.
(assert (not (= target (_ bv0 1024))))
(assert (= (bvand target (bvsub target (_ bv1 1024))) (_ bv0 1024)))
(define-fun present () Bool (= (bvand mask target) target))
(define-fun skip () Bool (and bind read-ok (= mask target)))
(define-fun write () Bool (and bind read-ok (not skip)))
(define-fun success () Bool (and read-ok (ite bind (or skip (and write write-ok)) present)))
(define-fun post () (_ BitVec 1024) (ite (and write write-ok) target mask))
; Successful binding has exactly the requested singleton in the stable model.
(push)(assert (and bind success (distinct post target)))(check-sat)(pop)
; Validating only never writes or changes the mask.
(push)(assert (and (not bind) (or write (distinct post mask))))(check-sat)(pop)
; Reading failed, no write and no success.
(push)(assert (and (not read-ok) (or write success)))(check-sat)(pop)
; Failed required write is not success.
(push)(assert (and write (not write-ok) success))(check-sat)(pop)
; Wider mask cannot take the fast path.
(push)(assert (and present (distinct mask target) skip))(check-sat)(pop)
; Fresh exact mask never writes.
(push)(assert (and bind read-ok (= mask target) write))(check-sat)(pop)
; Negative control: membership-only optimization can leave wider mask.
(push)(assert (and read-ok bind present (distinct mask target)))(check-sat)(pop)
; Negative control: stale snapshot can mismatch actual mask.
(push)(declare-const cached (_ BitVec 1024))(assert (= cached target))(assert (distinct mask target))(check-sat)(pop)
; Negative control: swallowing failed writes can falsely report success.
(push)(assert (and write (not write-ok) (distinct post target)))(check-sat)(pop)
