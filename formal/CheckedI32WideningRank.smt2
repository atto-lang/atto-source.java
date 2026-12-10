; Mathematical model of the Java interval widening helper; not compiler lowering.
; Canonical empty interval is (1,0). Nonempty intervals are signed i32.
(set-logic QF_LIA)
(define-fun lo32 () Int (- 2147483648))
(define-fun hi32 () Int 2147483647)
(define-fun empty ((l Int)(h Int)) Bool (> l h))
(define-fun valid ((l Int)(h Int)) Bool
  (or (and (= l 1)(= h 0)) (<= lo32 l h hi32)))
(define-fun sub ((l Int)(h Int)(p Int)(q Int)) Bool
  (or (empty l h) (and (not (empty p q)) (<= p l h q))))
(define-fun wl ((al Int)(ah Int)(bl Int)(bh Int)) Int
  (ite (empty al ah) bl (ite (empty bl bh) al (ite (< bl al) lo32 al))))
(define-fun wh ((al Int)(ah Int)(bl Int)(bh Int)) Int
  (ite (empty al ah) bh (ite (empty bl bh) ah (ite (> bh ah) hi32 ah))))
(define-fun rank ((l Int)(h Int)) Int
  (ite (empty l h) 0 (+ 1 (ite (= l lo32) 1 0) (ite (= h hi32) 1 0))))
(declare-const al Int)(declare-const ah Int)
(declare-const bl Int)(declare-const bh Int)
(declare-const cl Int)(declare-const ch Int)
(assert (and (valid al ah)(valid bl bh)(valid cl ch)))
(define-fun l () Int (wl al ah bl bh))
(define-fun h () Int (wh al ah bl bh))
(define-fun nl () Int (wl l h cl ch))
(define-fun nh () Int (wh l h cl ch))
; Well-formedness and containment of both operands.
(push)(assert (not (valid l h)))(check-sat)(pop)
(push)(assert (not (sub al ah l h)))(check-sat)(pop)
(push)(assert (not (sub bl bh l h)))(check-sat)(pop)
; Widen is stable exactly when the incoming interval is contained.
(push)(assert (xor (and (= al l)(= ah h)) (sub bl bh al ah)))(check-sat)(pop)
; Strict changes strictly increase bounded rank (at most three changes from bottom).
(push)(assert (or (< (rank l h) (rank al ah)) (> (rank l h) 3)))(check-sat)(pop)
(push)(assert (or (distinct al l)(distinct ah h)))(assert (<= (rank l h) (rank al ah)))(check-sat)(pop)
; Repeating the same incoming interval is stable.
(push)(assert (or (distinct (wl l h bl bh) l)(distinct (wh l h bl bh) h)))(check-sat)(pop)
; Composition preserves both previous and incoming states and strict rank progress.
(push)(assert (or (not (sub l h nl nh))(not (sub cl ch nl nh))))(check-sat)(pop)
(push)(assert (or (distinct l nl)(distinct h nh)))(assert (<= (rank nl nh) (rank l h)))(check-sat)(pop)
; Controls: ordinary finite hull can change without rank progress; dropping incoming loses containment.
(push)(assert (= al 0))(assert (= ah 0))(assert (= bl (- 1)))(assert (= bh 0))
(assert (= (rank al ah) (rank bl bh)))(assert (distinct al bl))(check-sat)(pop)
(push)(assert (not (sub bl bh al ah)))(check-sat)(pop)
