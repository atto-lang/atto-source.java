; Nonempty signed-i32 interval join, mathematical model of hull.
; Empty identity is modeled separately by the Java differential test.
(set-logic QF_LIA)
(declare-const al Int)(declare-const ah Int)
(declare-const bl Int)(declare-const bh Int)
(declare-const cl Int)(declare-const ch Int)
(declare-const x Int)
(define-fun mn ((a Int)(b Int)) Int (ite (< a b) a b))
(define-fun mx ((a Int)(b Int)) Int (ite (> a b) a b))
(define-fun valid ((l Int)(h Int)) Bool (and (<= (- 2147483648) l h 2147483647)))
(define-fun sub ((l Int)(h Int)(p Int)(q Int)) Bool (and (<= p l)(<= h q)))
(assert (and (valid al ah)(valid bl bh)(valid cl ch)))
; The hull is valid and contains both inputs.
(push)(assert (not (valid (mn al bl) (mx ah bh))))(check-sat)(pop)
(push)(assert (not (sub al ah (mn al bl) (mx ah bh))))(check-sat)(pop)
(push)(assert (not (sub bl bh (mn al bl) (mx ah bh))))(check-sat)(pop)
; The hull is the least upper bound.
(push)(assert (sub al ah cl ch))(assert (sub bl bh cl ch))(assert (not (sub (mn al bl) (mx ah bh) cl ch)))(check-sat)(pop)
; Commutativity, associativity, idempotence.
(push)(assert (or (distinct (mn al bl) (mn bl al))(distinct (mx ah bh) (mx bh ah))))(check-sat)(pop)
(push)(assert (or (distinct (mn (mn al bl) cl) (mn al (mn bl cl)))(distinct (mx (mx ah bh) ch) (mx ah (mx bh ch)))))(check-sat)(pop)
(push)(assert (or (distinct (mn al al) al)(distinct (mx ah ah) ah)))(check-sat)(pop)
; Concrete witnesses expose intersection-as-join and dropping an input.
(push)(assert (< ah bl))(assert (not (sub al ah (mx al bl) (mn ah bh))))(check-sat)(pop)
(push)(assert (< ah bl))(assert (not (sub bl bh al ah)))(check-sat)(pop)
