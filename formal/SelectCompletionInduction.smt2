; Abstract select completion. outcome: 0 pending, 1 return, 2 raise, 3 cancel.
(set-logic QF_LIA)
(declare-const winner Bool)
(declare-const outcome Int)
(declare-const cleaned Bool)
(declare-const published Bool)
(declare-const event Int)
(define-fun valid ((w Bool) (o Int) (c Bool) (p Bool)) Bool
  (and (<= 0 o) (<= o 3)
       (=> (or (= o 1) (= o 2)) w)
       (=> c (distinct o 0))
       (=> p c)))
(define-fun next-win () Bool
  (or winner (and (not published) (= event 0) (= outcome 0))))
(define-fun next-out () Int
  (ite (and (not published) (= outcome 0))
       (ite (= event 3) 3 (ite (and winner (or (= event 1) (= event 2))) event 0))
       outcome))
(define-fun next-clean () Bool
  (or cleaned (and (not published) (= event 4) (distinct outcome 0))))
(define-fun next-pub () Bool
  (or published (and (= event 5) (distinct outcome 0) cleaned)))

(push)
(assert (not (valid false 0 false false)))
(check-sat)
(pop)
(assert (valid winner outcome cleaned published))
(assert (and (<= 0 event) (<= event 5)))
(push)
(assert (not (valid next-win next-out next-clean next-pub)))
(check-sat)
(pop)
(push)
(assert (and (distinct outcome 0) (distinct next-out outcome)))
(check-sat)
(pop)
(push)
(assert (and published
  (or (distinct winner next-win) (distinct outcome next-out)
      (distinct cleaned next-clean) (distinct published next-pub))))
(check-sat)
(pop)
; Negative control: publication without cleanup breaks the invariant.
(push)
(assert (not (valid next-win next-out next-clean
  (or published (and (= event 5) (distinct outcome 0))))))
(check-sat)
(pop)
; Negative control: cancellation that overwrites a selected return.
(push)
(assert (= outcome 1))
(assert (= event 3))
(assert (distinct outcome (ite (= event 3) 3 next-out)))
(check-sat)
(pop)
