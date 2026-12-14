; Abstract signed monotonic clock subtraction, not scheduling or wall-clock proof.
(set-logic QF_BV)
(declare-const now (_ BitVec 64))
(declare-const started (_ BitVec 64))
(declare-const threshold (_ BitVec 64))
(define-fun max64 () (_ BitVec 64) #x7fffffffffffffff)
(define-fun zero64 () (_ BitVec 64) #x0000000000000000)
(define-fun delta () (_ BitVec 65) (bvsub ((_ sign_extend 1) now) ((_ sign_extend 1) started)))
(define-fun max65 () (_ BitVec 65) ((_ zero_extend 1) max64))
(define-fun elapsed () (_ BitVec 64) (bvsub now started))
(define-fun result () (_ BitVec 64) (ite (or (bvslt now started) (bvslt elapsed zero64)) max64 elapsed))
(assert (and (bvsgt threshold zero64) (bvsle threshold max64)))
; Nonnegative output for every pair of signed readings.
(push) (assert (bvslt result zero64)) (check-sat) (pop)
; Regressing clock fails toward fairness.
(push) (assert (bvslt now started)) (assert (distinct result max64)) (check-sat) (pop)
; Positive mathematical difference beyond signed max fails toward fairness.
(push) (assert (bvsgt delta max65)) (assert (distinct result max64)) (check-sat) (pop)
; Representable nonnegative difference is exact, including zero and max.
(push) (assert (and (bvsge delta (_ bv0 65)) (bvsle delta max65))) (assert (distinct ((_ zero_extend 1) result) delta)) (check-sat) (pop)
; No lost overdue decision for positive configured threshold.
(push) (assert (or (bvslt delta (_ bv0 65)) (bvsge delta ((_ zero_extend 1) threshold)))) (assert (bvslt result threshold)) (check-sat) (pop)
; Nonvacuity: genuinely fresh reading can avoid cooperation.
(push) (assert (= now started)) (assert (bvslt result threshold)) (check-sat) (pop)
; Mutation: remove overflow check, signed difference wraps negative.
(push) (assert (bvsge now started)) (assert (bvsgt delta max65)) (assert (bvslt elapsed threshold)) (check-sat) (pop)
; Mutation: remove regression check, negative mathematical delta wraps positive small.
(push) (assert (bvslt now started)) (assert (bvsge elapsed zero64)) (assert (bvslt elapsed threshold)) (check-sat) (pop)
