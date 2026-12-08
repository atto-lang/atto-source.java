; Abstract signed i32 refinement of replay-window offset arithmetic.
; Assumes admitted metadata and count; does not prove compiler correspondence.
(set-logic QF_BV)
(set-option :timeout 10000)
(declare-const cap (_ BitVec 32))
(declare-const floor (_ BitVec 32))
(declare-const ack (_ BitVec 32))
(declare-const sent (_ BitVec 32))
(declare-const produced (_ BitVec 32))
(declare-const count (_ BitVec 32))
(declare-const offset (_ BitVec 32))
(declare-const maximum (_ BitVec 32))
(declare-const i (_ BitVec 32))
(define-fun z () (_ BitVec 32) #x00000000)
(define-fun max () (_ BitVec 32) #x7fffffff)
(define-fun wide ((v (_ BitVec 32))) (_ BitVec 64) ((_ sign_extend 32) v))
(define-fun unacked () (_ BitVec 32) (bvsub produced ack))
(define-fun free () (_ BitVec 32) (bvsub cap unacked))
(define-fun end () (_ BitVec 32) (bvadd produced count))
(define-fun offset-ok () Bool (bvsle produced (bvsub max count)))
(define-fun admit () Bool (and offset-ok (bvsle count free)))
(define-fun available () (_ BitVec 32) (bvsub produced offset))
(define-fun read-count () (_ BitVec 32) (ite (bvslt available maximum) available maximum))
(define-fun read-ok () Bool (and (bvsle floor offset) (bvsle offset produced) (bvsle #x00000001 maximum) (bvsle maximum #x00010000)))
(assert (and (bvsle #x00000001 cap) (bvsle cap #x00200000)
  (bvsle z floor) (bvsle floor ack) (bvsle ack sent) (bvsle sent produced)
  (bvsle (bvsub produced floor) cap)
  (bvsle #x00000001 count) (bvsle count #x00010000)))
; 1. Subtraction agrees with wider mathematical arithmetic.
(push) (assert (distinct (wide unacked) (bvsub (wide produced) (wide ack)))) (check-sat) (pop)
; 2. Remaining capacity neither wraps nor goes negative.
(push) (assert (or (bvslt free z) (bvsgt free cap) (distinct (wide free) (bvsub (wide cap) (bvsub (wide produced) (wide ack)))))) (check-sat) (pop)
; 3. The preflight is equivalent to widened end range.
(push) (assert (xor offset-ok (bvsle (bvadd (wide produced) (wide count)) (wide max)))) (check-sat) (pop)
; 4. Admitted end is exact, nonnegative and strictly grows.
(push) (assert admit) (assert (or (distinct (wide end) (bvadd (wide produced) (wide count))) (bvsle end produced))) (check-sat) (pop)
; 5. Admitted append maintains bounded unacknowledged occupancy.
(push) (assert admit) (assert (or (bvslt (bvsub end ack) z) (bvsgt (bvsub end ack) cap))) (check-sat) (pop)
; 6. Every append index is exact and less than end.
(push) (assert admit) (assert (bvsle z i)) (assert (bvslt i count)) (assert (or (bvslt (bvadd produced i) produced) (bvsge (bvadd produced i) end) (distinct (wide (bvadd produced i)) (bvadd (wide produced) (wide i))))) (check-sat) (pop)
; 7. Read count stays in the requested and available bounds.
(push) (assert read-ok) (assert (or (bvslt read-count z) (bvsgt read-count maximum) (bvsgt read-count available))) (check-sat) (pop)
; 8. Every admitted read index lies inside retained produced bytes.
(push) (assert read-ok) (assert (bvsle z i)) (assert (bvslt i read-count)) (assert (or (bvslt (bvadd offset i) floor) (bvsge (bvadd offset i) produced) (distinct (wide (bvadd offset i)) (bvadd (wide offset) (wide i))))) (check-sat) (pop)
; 9. At produced tail, no read iteration is possible.
(push) (assert read-ok) (assert (= offset produced)) (assert (distinct read-count z)) (check-sat) (pop)
; 10. Mutation control: omitting offset guard allows signed overflow.
(push) (assert (bvsle count free)) (assert (bvslt end z)) (check-sat) (pop)
; 11. Mutation control: omitting capacity guard allows excessive occupancy.
(push) (assert offset-ok) (assert (bvsgt (bvsub end ack) cap)) (check-sat) (pop)
; 12. Nonvacuity: maximum signed end is reachable without overflow.
(push) (assert admit) (assert (= end max)) (check-sat) (pop)
