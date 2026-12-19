; Signed i64 two-resource charge: abstract arithmetic refinement, not runtime proof.
(set-logic QF_BV)
(declare-const l1 (_ BitVec 64))
(declare-const l2 (_ BitVec 64))
(declare-const u1 (_ BitVec 64))
(declare-const u2 (_ BitVec 64))
(declare-const c1 (_ BitVec 64))
(declare-const c2 (_ BitVec 64))
(define-fun zero () (_ BitVec 64) #x0000000000000000)
(define-fun wide ((x (_ BitVec 64))) (_ BitVec 65) ((_ sign_extend 1) x))
(assert (and (bvsge u1 zero) (bvsge u2 zero) (bvsle u1 l1) (bvsle u2 l2)))
(define-fun r1 () (_ BitVec 64) (bvsub l1 u1))
(define-fun r2 () (_ BitVec 64) (bvsub l2 u2))
(define-fun ok1 () Bool (and (bvsge c1 zero) (bvsle c1 r1)))
(define-fun ok2 () Bool (and (bvsge c2 zero) (bvsle c2 r2)))
(define-fun admit () Bool (and ok1 ok2))
(define-fun s1 () (_ BitVec 65) (bvadd (wide u1) (wide c1)))
(define-fun s2 () (_ BitVec 65) (bvadd (wide u2) (wide c2)))
(define-fun ideal () Bool (and (bvsge c1 zero) (bvsge c2 zero) (bvsle s1 (wide l1)) (bvsle s2 (wide l2))))
(define-fun n1 () (_ BitVec 64) (ite admit (bvadd u1 c1) u1))
(define-fun n2 () (_ BitVec 64) (ite admit (bvadd u2 c2) u2))
; Remaining budget subtraction is exact and nonnegative.
(push)(assert (or (bvslt r1 zero) (bvslt r2 zero) (distinct (wide r1) (bvsub (wide l1) (wide u1))) (distinct (wide r2) (bvsub (wide l2) (wide u2)))))(check-sat)(pop)
; Checked subtraction admission equals widened mathematical admission.
(push)(assert (distinct admit ideal))(check-sat)(pop)
; Admitted sums do not wrap.
(push)(assert (and admit (or (distinct (wide n1) s1) (distinct (wide n2) s2))))(check-sat)(pop)
; Both charged totals stay between old use and limit.
(push)(assert (or (bvslt n1 u1) (bvslt n2 u2) (bvsgt n1 l1) (bvsgt n2 l2)))(check-sat)(pop)
; Rejected charges preserve both totals.
(push)(assert (and (not admit) (or (distinct n1 u1) (distinct n2 u2))))(check-sat)(pop)
; Negative charges cannot be admitted.
(push)(assert (and admit (or (bvslt c1 zero) (bvslt c2 zero))))(check-sat)(pop)
; Positive witness: simultaneous exact exhaustion.
(push)(assert (and admit (bvsgt c1 zero) (bvsgt c2 zero) (= n1 l1) (= n2 l2)))(check-sat)(pop)
; Mutation witness: signed wrapped addition passes a naive upper-bound check.
(push)(assert (and (bvsge c1 zero) (bvsle (bvadd u1 c1) l1) (bvsgt s1 (wide l1))))(check-sat)(pop)
; Mutation witness: charging each resource independently breaks atomic rejection.
(push)(assert (and ok1 (not ok2) (bvsgt c1 zero) (distinct (bvadd u1 c1) n1)))(check-sat)(pop)
