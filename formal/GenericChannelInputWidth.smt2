; Two direct known Channel payload witnesses for one generic slot.
; Width tags denote source widths, independently of the erased numeric type.
(set-logic QF_BV)
(declare-const first (_ BitVec 3))
(declare-const second (_ BitVec 3))
(declare-const explicit (_ BitVec 3))
(declare-const specified Bool)

(define-fun expected () (_ BitVec 3) (ite specified explicit first))
(define-fun accepted () Bool (and (= first expected) (= second expected)))

; No two different known widths can be admitted at the same slot.
(push)
(assert accepted)
(assert (distinct first second))
(check-sat)
(pop)

; No known input can disagree with the explicit source type.
(push)
(assert (and accepted specified (or (distinct first explicit) (distinct second explicit))))
(check-sat)
(pop)

; Inference admits matching known widths.
(push)
(assert (and accepted (not specified) (= first #b001)))
(check-sat)
(pop)

; An explicit equal width is also admitted.
(push)
(assert (and accepted specified (= explicit #b001)))
(check-sat)
(pop)

; Mutant: comparing only the second witness admits a width disagreement.
(push)
(assert (and specified (= second explicit) (distinct first second)))
(check-sat)
(pop)
