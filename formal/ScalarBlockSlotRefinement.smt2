; Local inductive proof obligations over arbitrary mathematical indices/values.
; Not a proof that compiler-generated maps satisfy these assumptions.
(set-logic QF_AUFLIA)
(declare-const cells (Array Int Int))
(declare-const scratch (Array Int Int))
(declare-const mapping (Array Int Int))
(declare-const live Int)
(declare-const dst Int)
(declare-const newval Int)
(declare-const i Int)
(declare-const j Int)
(declare-const n Int)

; 1. Non-aliasing of a still-live value with the overwritten cell preserves it.
(push)
(assert (distinct live dst))
(assert (distinct (select (store cells dst newval) live) (select cells live)))
(check-sat)
(pop)

; 2. The newly defined value is present after writing its assigned cell.
(push)
(assert (distinct (select (store cells dst newval) dst) newval))
(check-sat)
(pop)

; 3. Staging one argument does not change any previously staged distinct argument.
(push)
(assert (distinct i j))
(assert (distinct (select (store scratch i (select cells (select mapping i))) j)
                  (select scratch j)))
(check-sat)
(pop)

; 4. Staging records the exact predecessor value for the current argument.
(push)
(assert (distinct (select (store scratch i (select cells (select mapping i))) i)
                  (select cells (select mapping i))))
(check-sat)
(pop)

; 5. Given a correct scratch entry, writing the target parameter is correct.
(push)
(assert (= (select scratch i) (select cells (select mapping i))))
(assert (distinct (select (store cells i (select scratch i)) i)
                  (select cells (select mapping i))))
(check-sat)
(pop)

; 6. Writing a new parameter preserves distinct previously written parameters.
(push)
(assert (distinct i j))
(assert (distinct (select (store cells i (select scratch i)) j)
                  (select cells j)))
(check-sat)
(pop)

; 7. Each staged-copy loop writes only inside its declared extent.
(push)
(assert (and (<= 0 i) (< i n)))
(assert (not (and (<= 0 (+ i 1)) (<= (+ i 1) n))))
(check-sat)
(pop)

; Negative control: missing live/destination non-aliasing admits a clobber.
(push)
(assert (= live dst))
(assert (distinct newval (select cells live)))
(assert (distinct (select (store cells dst newval) live) (select cells live)))
(check-sat)
(pop)

; Negative control: sequential swap without staging reads a clobbered value.
(push)
(assert (distinct (select cells 0) (select cells 1)))
(define-fun after-first () (Array Int Int) (store cells 0 (select cells 1)))
(define-fun after-second () (Array Int Int) (store after-first 1 (select after-first 0)))
(assert (distinct (select after-second 1) (select cells 0)))
(check-sat)
(pop)
(exit)
