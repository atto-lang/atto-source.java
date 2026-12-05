; Abstract reservation for up to 64 backing allocations. Serialized transitions,
; trusted allocator reports; no memory addresses or concurrent implementation proof.
(set-logic QF_BV)
(declare-const selected (_ BitVec 64))
(declare-const live (_ BitVec 64))
(declare-const bit (_ BitVec 64))
(declare-const held Bool)
(declare-const closing Bool)
(declare-const op (_ BitVec 3))
(define-fun z () (_ BitVec 64) (_ bv0 64))
(define-fun inv ((l (_ BitVec 64)) (h Bool) (c Bool)) Bool
 (and (= (bvand l (bvnot selected)) z) (=> (distinct l z) h) (=> c h)))
(assert (inv live held closing))
(assert (and (distinct bit z) (= (bvand bit (bvsub bit (_ bv1 64))) z)))
(define-fun alloc () Bool (and (= op #b000) held (not closing) (distinct (bvand selected bit) z) (= (bvand live bit) z)))
(define-fun beginClose () Bool (and (= op #b001) held (not closing)))
(define-fun release () Bool (and (= op #b010) held closing (distinct (bvand live bit) z)))
(define-fun refund () Bool (and (= op #b011) held closing (= live z)))
(define-fun nl () (_ BitVec 64) (ite alloc (bvor live bit) (ite release (bvand live (bvnot bit)) live)))
(define-fun nh () Bool (and held (not refund)))
(define-fun nc () Bool (and (or closing beginClose) (not refund)))
; 1 invariant preserved.
(push)(assert (not (inv nl nh nc)))(check-sat)(pop)
; 2 no refund with any remaining backing.
(push)(assert refund)(assert (distinct live z))(check-sat)(pop)
; 3 release does not clear any peer bit or refund the reservation.
(push)(assert release)(assert (or (distinct (bvand nl (bvnot bit)) (bvand live (bvnot bit))) (not nh)))(check-sat)(pop)
; 4 closing forbids new allocations.
(push)(assert closing)(assert alloc)(check-sat)(pop)
; 5 duplicate release is denied.
(push)(assert (= (bvand live bit) z))(assert release)(check-sat)(pop)
; 6 refund completes the scope; no live backing or closing state remains.
(push)(assert refund)(assert (or (distinct nl z) nh nc))(check-sat)(pop)
; 7 mutant refunds after freeing only one of several backing allocations.
(push)(assert release)(assert (distinct nl z))(assert (not (inv nl false false)))(check-sat)(pop)
; 8 mutant permits allocating while closing.
(push)(assert held)(assert closing)(assert (= op #b000))(assert (distinct (bvand selected bit) z))(assert (= (bvand live bit) z))(assert (not alloc))(check-sat)(pop)
; 9 valid refund after all backing is released.
(push)(assert refund)(check-sat)(pop)
