; DSP admission and sentinel contracts for canonical fixture 82383c52ee509a95df805c33d498d3dc2f4b6a7c.
; Reference arithmetic only; no compiler or FIFO correspondence claim.
(set-logic QF_LIA)
(declare-const n Int)
(declare-const s Int)
(declare-const x Int)
(declare-const o Int)
(define-fun sentinel () Int (- 9223372036854775807))
(define-fun countOK () Bool (and (<= 1 n) (<= n 65536)))
(define-fun sample ((v Int)) Bool (and (<= (- 32768) v) (<= v 32767)))
(define-fun window ((v Int) (c Int)) Bool (and (<= (* (- 32768) c) v) (<= v (* 32767 c))))
(define-fun appendOK () Bool (and (<= 0 n) (< n 65536) (sample x) (window s n)))
(define-fun replaceOK () Bool (and countOK (sample o) (sample x) (window s n) (window (- s o) (- n 1))))
; No admitted append can alias the invalid sentinel.
(push)
(assert (and appendOK (= (+ s x) sentinel)))
(check-sat)
(pop)
; No admitted replacement can alias the invalid sentinel.
(push)
(assert (and replaceOK (= (+ (- s o) x) sentinel)))
(check-sat)
(pop)
; Empty append accepts only the zero starting sum.
(push)
(assert (and appendOK (= n 0) (not (= s 0))))
(check-sat)
(pop)
; Full windows cannot append.
(push)
(assert (and appendOK (= n 65536)))
(check-sat)
(pop)
; One-element replacement must remove exactly the stored sum.
(push)
(assert (and replaceOK (= n 1) (not (= o s))))
(check-sat)
(pop)
; A one-element replacement returns exactly the new sample.
(push)
(assert (and replaceOK (= n 1) (not (= (+ (- s o) x) x))))
(check-sat)
(pop)
; The lowest i64 cannot reach average negation after admission.
(push)
(assert (and countOK (window s n) (= s (- 9223372036854775808))))
(check-sat)
(pop)
; Removing the final remaining-window guard would admit an invalid replacement.
(push)
(assert (and countOK (sample o) (sample x) (window s n) (not replaceOK) (not (window (+ (- s o) x) n))))
(check-sat)
(pop)
; Empty initial window and valid negative sample are a legal append.
(push)
(assert (and appendOK (= n 0) (= s 0) (= x (- 32768))))
(check-sat)
(pop)
; Full-window replacement is legal with consistent inputs.
(push)
(assert (and replaceOK (= n 65536) (= s (- 2147483648)) (= o (- 32768)) (= x 32767)))
(check-sat)
(pop)
