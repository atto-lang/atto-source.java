; Exact eight-destination metadata lemma for Java ScalarBlockStackC.
; For one source slot, mask records the pending destinations that read it.
; Count and XOR of distinct destination IDs are derived from membership.
; This proves a local removal/singleton lemma, not queue ordering, global
; graph refinement or native frame size. Bound matches current MIR arity.
(set-logic QF_BV)
(declare-const mask (_ BitVec 8))
(declare-const d (_ BitVec 3))
(declare-const j (_ BitVec 3))
(define-fun bit ((k (_ BitVec 3))) (_ BitVec 8) (bvshl #x01 ((_ zero_extend 5) k)))
(define-fun member ((m (_ BitVec 8)) (k (_ BitVec 3))) Bool
  (distinct (bvand m (bit k)) #x00))
(define-fun count ((m (_ BitVec 8))) (_ BitVec 4) (bvadd (bvadd (bvadd (bvadd (bvadd (bvadd (bvadd (ite (member m #b000) #x1 #x0) (ite (member m #b001) #x1 #x0)) (ite (member m #b010) #x1 #x0)) (ite (member m #b011) #x1 #x0)) (ite (member m #b100) #x1 #x0)) (ite (member m #b101) #x1 #x0)) (ite (member m #b110) #x1 #x0)) (ite (member m #b111) #x1 #x0)))
(define-fun usersXor ((m (_ BitVec 8))) (_ BitVec 3) (bvxor (bvxor (bvxor (bvxor (bvxor (bvxor (bvxor (ite (member m #b000) #b000 #b000) (ite (member m #b001) #b001 #b000)) (ite (member m #b010) #b010 #b000)) (ite (member m #b011) #b011 #b000)) (ite (member m #b100) #b100 #b000)) (ite (member m #b101) #b101 #b000)) (ite (member m #b110) #b110 #b000)) (ite (member m #b111) #b111 #b000)))
(define-fun n () (_ BitVec 4) (count mask))
(define-fun x () (_ BitVec 3) (usersXor mask))
; 1-3: count bound, empty equivalence and exact singleton recovery.
(push)(assert (bvugt n #x8))(check-sat)(pop)
(push)(assert (distinct (= n #x0) (= mask #x00)))(check-sat)(pop)
(push)(assert (= n #x1))(assert (distinct mask (bit x)))(check-sat)(pop)
; Model one removal of an actually pending consumer.
(assert (member mask d))
(define-fun nextMask () (_ BitVec 8) (bvand mask (bvnot (bit d))))
(define-fun nextCount () (_ BitVec 4) (bvsub n #x1))
(define-fun nextXor () (_ BitVec 3) (bvxor x d))
; 4-9: removal, peer isolation, exact count and XOR, ready transition,
; singleton cycle break recovers the only consumer, including destination 0.
(push)(assert (member nextMask d))(check-sat)(pop)
(push)(assert (distinct j d))(assert (distinct (member nextMask j) (member mask j)))(check-sat)(pop)
(push)(assert (distinct nextCount (count nextMask)))(check-sat)(pop)
(push)(assert (distinct nextXor (usersXor nextMask)))(check-sat)(pop)
(push)(assert (distinct (= nextCount #x0) (= nextMask #x00)))(check-sat)(pop)
(push)(assert (= n #x1))(assert (or (distinct x d) (distinct nextXor #b000)))(check-sat)(pop)
; 10-12: positive controls for sole zero ID, two IDs and full mask.
(push)(assert (= d #b000))(assert (= n #x1))(assert (= x #b000))(assert (= nextCount #x0))(check-sat)(pop)
(push)(assert (= n #x2))(assert (= nextCount #x1))(assert (member nextMask nextXor))(check-sat)(pop)
(push)(assert (= mask #xff))(assert (= nextCount #x7))(check-sat)(pop)
