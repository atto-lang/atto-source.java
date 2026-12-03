; Sequential reference for a selected procedural arm's cleanup and continuation.
; A suffix of active scopes exits on arm fallthrough. Explicit return exits
; every active scope in the callable. Depth 1 denotes its outermost scope.
; This models one cleanup receipt per exited scope and assumes it terminates.
; Value arms, detached work, exceptions, and actual lowering are out of scope.
(set-logic QF_LIA)

(declare-const depth Int)
(declare-const enclosing Int)
(declare-const returning Bool)
(declare-const next Int)
(declare-const completed Int)
(declare-const observed Int)

(define-fun input-valid () Bool
  (and (<= 0 enclosing) (< enclosing depth)))
(define-fun stop () Int (ite returning 0 enclosing))
(define-fun inv ((pending Int) (drained Int)) Bool
  (and (<= stop pending) (<= pending depth) (<= 0 drained)
       (= (+ pending drained) depth)))
(define-fun step ((pending Int) (drained Int) (after Int) (done Int) (receipt Int)) Bool
  (and (> pending stop)
       (= receipt pending)
       (= after (- pending 1))
       (= done (+ drained 1))))
(define-fun may-publish-return ((pending Int)) Bool
  (and returning (= pending stop)))
(define-fun may-resume-caller-body ((pending Int)) Bool
  (and (not returning) (= pending stop)))

; Establish the partition of pending and completed scope positions.
(push)
(assert input-valid)
(assert (not (inv depth 0)))
(check-sat)
(pop)

; An enabled unwind step always preserves the partition and emits the next LIFO receipt.
(push)
(assert input-valid)
(assert (inv next completed))
(declare-const after Int)
(declare-const done Int)
(assert (step next completed after done observed))
(assert (not (and (inv after done) (< after next) (= observed (- depth completed)))))
(check-sat)
(pop)

; Successive positions cannot emit the same cleanup receipt.
(push)
(assert input-valid)
(assert (inv next completed))
(declare-const after Int)
(declare-const done Int)
(declare-const last Int)
(declare-const total Int)
(declare-const second Int)
(assert (step next completed after done observed))
(assert (step after done last total second))
(assert (<= observed second))
(check-sat)
(pop)

; A return reaches its continuation only after exactly all active scopes unwind.
(push)
(assert input-valid)
(assert (inv next completed))
(assert (may-publish-return next))
(assert (or (not (= completed depth)) (may-resume-caller-body next)))
(check-sat)
(pop)

; Fallthrough keeps enclosing scopes active and cannot publish a return.
(push)
(assert input-valid)
(assert (inv next completed))
(assert (may-resume-caller-body next))
(assert (or (not (= next enclosing)) (not (= completed (- depth enclosing)))
            (may-publish-return next)))
(check-sat)
(pop)

; Controls: a valid active drain, a completed callable return, and completed fallthrough.
(push)
(assert input-valid)
(assert (inv next completed))
(assert (> next stop))
(check-sat)
(pop)
(push)
(assert input-valid)
(assert (inv next completed))
(assert (may-publish-return next))
(assert (> enclosing 0))
(check-sat)
(pop)
(push)
(assert input-valid)
(assert (inv next completed))
(assert (may-resume-caller-body next))
(assert (> enclosing 0))
(check-sat)
(pop)

; Mutation: treating return as ordinary fallthrough leaves a live enclosing scope.
(push)
(assert input-valid)
(assert returning)
(assert (> enclosing 0))
(assert (= next enclosing))
(assert (inv next completed))
(assert (< completed depth))
(check-sat)
(pop)

; Mutation: skipping one pending cleanup without a receipt breaks conservation.
(push)
(assert input-valid)
(assert (inv next completed))
(assert (> next stop))
(assert (not (inv (- next 1) completed)))
(check-sat)
(pop)
