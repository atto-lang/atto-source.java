(set-logic QF_BV)
(declare-const outer (_ BitVec 8))
(declare-const first (_ BitVec 8))
(declare-const second (_ BitVec 8))
(declare-const nested (_ BitVec 8))
(declare-const name (_ BitVec 8))
(assert (distinct name #x00))
(assert (= (bvand name (bvsub name #x01)) #x00))
(define-fun has ((env (_ BitVec 8))) Bool (distinct (bvand env name) #x00))
(define-fun left () (_ BitVec 8) (bvor outer first))
(define-fun right () (_ BitVec 8) (bvor outer second))
(define-fun inner () (_ BitVec 8) (bvor left nested))
(define-fun restored-left () (_ BitVec 8) left)
(define-fun restored-outer () (_ BitVec 8) outer)
; Parent membership persists across nested declarations.
(push)(assert (has outer))(assert (not (and (has left) (has right) (has inner))))(check-sat)(pop)
; Sibling branch membership depends only on parent and own declarations.
(push)(assert (not (= (has right) (or (has outer) (has second)))))(check-sat)(pop)
; Local declaration in inner scope cannot persist past inner exit.
(push)(assert (not (has left)))(assert (has nested))(assert (has restored-left))(check-sat)(pop)
; Exit preserves outer membership even with multiple nested declarations.
(push)(assert (not (= (has restored-outer) (has outer))))(check-sat)(pop)
; A name defined only by first branch is not in second branch.
(push)(assert (not (has outer)))(assert (has first))(assert (not (has second)))(assert (has right))(check-sat)(pop)
; Shadowed outer names remain available on exit.
(push)(assert (has outer))(assert (has first))(assert (not (has restored-outer)))(check-sat)(pop)
; Nonvacuity: nested-only binding is visible in inner scope.
(push)(assert (not (has left)))(assert (has nested))(assert (has inner))(check-sat)(pop)
; Nonvacuity: independent sibling declarations can both be visible within own arms.
(push)(assert (not (has outer)))(assert (has first))(assert (has second))(assert (and (has left) (has right)))(check-sat)(pop)
