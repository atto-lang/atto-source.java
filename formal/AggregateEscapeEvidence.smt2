; Contract of the linear-trace escape-evidence adapter, not a proof of
; source provenance, CFG completeness, generated code or physical storage.
(set-logic QF_BV)
(declare-const mask (_ BitVec 8))
(declare-const weaker (_ BitVec 8))
(declare-const complete Bool)
(declare-const escaped Bool)
(declare-const crossed Bool)
(declare-const dynamic Bool)
(declare-const trace_valid Bool)
(define-fun admitted ((m (_ BitVec 8))) Bool
  (and trace_valid complete
       (= (bvand m #xf8) #x00)
       (or (= (bvand m #x03) #x00) escaped)
       (or (= (bvand m #x04) #x00) crossed)))
(define-fun storage () (_ BitVec 2)
  (ite (or dynamic escaped) #b10 (ite crossed #b01 #b00)))
; Acceptance cannot widen the validated trace domain.
(push)
(assert (and (admitted mask) (not trace_valid)))
(check-sat) ; unsat
(pop)
; Stack cannot contain a dynamic, escaped or suspended live value.
(push)
(assert (and (admitted mask) (= storage #b00)
             (or dynamic escaped crossed (not (= mask #x00)))))
(check-sat) ; unsat
(pop)
; Continuation cannot be a heap case, and requires a suspension.
(push)
(assert (and (admitted mask) (= storage #b01)
             (or dynamic escaped (not crossed) (not (= (bvand mask #x03) #x00)))))
(check-sat) ; unsat
(pop)
; Return or longer-store evidence always forces same-actor heap placement.
(push)
(assert (and (admitted mask) (not (= (bvand mask #x03) #x00))
             (not (= storage #b10))))
(check-sat) ; unsat
(pop)
; A subset of admitted evidence remains admitted for the same valid trace.
(push)
(assert (and (admitted mask) (= (bvand weaker mask) weaker)
             (not (admitted weaker))))
(check-sat) ; unsat
(pop)
; No unsupported bit or missing complete flag can pass.
(push)
(assert (and (admitted mask)
             (or (not complete) (not (= (bvand mask #xf8) #x00)))))
(check-sat) ; unsat
(pop)
; Non-vacuity: all three placements have a legal witness.
(push)
(assert (and (admitted mask) (= storage #b00)))
(check-sat) ; sat
(pop)
(push)
(assert (and (admitted mask) (= mask #x04) (= storage #b01)))
(check-sat) ; sat
(pop)
(push)
(assert (and (admitted mask) (= mask #x07) (= storage #b10)))
(check-sat) ; sat
(pop)
; Mutation control: ignoring return evidence would admit a stack value
; contradicted by its supplied evidence. The full gate rejects this case.
(push)
(assert (and trace_valid complete (= mask #x01) (= storage #b00)
             (not (admitted mask))))
(check-sat) ; sat
(pop)
; A zero mask can still require heap storage; facts do not replace trace.
(push)
(assert (and (admitted mask) (= mask #x00) escaped (= storage #b10)))
(check-sat) ; sat
(pop)
