; Reference machine arithmetic for bounded replay offsets; not compiler refinement.
(set-logic QF_BV)
(set-option :timeout 10000)
(declare-const c (_ BitVec 32))
(declare-const n (_ BitVec 32))
(declare-const d (_ BitVec 32))
(declare-const r (_ BitVec 32))
(define-fun zero () (_ BitVec 32) #x00000000)
(define-fun max () (_ BitVec 32) #x7fffffff)
(define-fun twice () (_ BitVec 32) (bvadd c c))
(define-fun wide ((x (_ BitVec 32))) (_ BitVec 33) ((_ zero_extend 1) x))
(assert (and (bvuge c #x00000001) (bvule c #x00200000)))
(assert (and (bvule n max) (bvule d twice) (bvult r c)))
(define-fun admit () Bool (bvule d (bvsub max n)))
(define-fun sumwide () (_ BitVec 33) (bvadd (wide n) (wide d)))
(define-fun z () (_ BitVec 32) (bvadd r d))
(define-fun folded () (_ BitVec 32) (ite (bvult z c) z (ite (bvult z twice) (bvsub z c) (bvsub z twice))))
; Guard must equal a widened mathematical endpoint check.
(push)(assert (distinct admit (bvule sumwide (wide max))))(check-sat)(pop)
; 2*c and r+d fit in signed i32, independently of endpoint admission.
(push)(assert (or (bvsgt twice max) (bvslt twice zero) (bvslt z zero) (distinct (wide z) (bvadd (wide r) (wide d)))))(check-sat)(pop)
; Accepted absolute offset cannot wrap or change sign.
(push)(assert admit)(assert (or (bvslt (bvadd n d) zero) (distinct (wide (bvadd n d)) sumwide)))(check-sat)(pop)
; Folded remainder lies in range.
(push)(assert (bvuge folded c))(check-sat)(pop)
; Selected subtraction never underflows.
(push)(assert (or (and (bvuge z c) (bvult z twice) (bvugt (bvsub z c) max)) (and (bvuge z twice) (bvugt (bvsub z twice) max))))(check-sat)(pop)
; Counterexample: signed endpoint check after overflowing addition admits a bad sum.
(push)(assert (not admit))(assert (bvsle (bvadd n d) max))(check-sat)(pop)
; Counterexample: a single subtraction does not always normalize r+d.
(push)(assert (bvuge z twice))(assert (bvuge (bvsub z c) c))(check-sat)(pop)
; Nonvacuity: legal maximum endpoint, upper capacity and two-subtraction path.
(push)(assert (= c #x00200000))(assert (= d twice))(assert (= n (bvsub max d)))(assert (= r (bvsub c #x00000001)))(assert admit)(assert (bvuge z twice))(check-sat)(pop)
