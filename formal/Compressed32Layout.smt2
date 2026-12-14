; Mathematical representation obligations, not allocator authorization or liveness.
(set-logic QF_LIA)
(define-fun U () Int 4294967295)
(define-fun SPAN () Int (* 8 U))
(define-fun valid-word ((w Int)) Bool (and (<= 1 w) (<= w U)))
(define-fun decode ((w Int)) Int (* 8 (- w 1)))
(define-fun enc ((o Int)) Int (+ 1 (div o 8)))
(define-fun valid-offset ((o Int)) Bool (and (<= 0 o) (<= o (- SPAN 8)) (= (mod o 8) 0)))
(declare-const w Int)
(declare-const v Int)
(declare-const o Int)
(declare-const cap Int)
(declare-const n Int)
; 1. Every valid word decodes to aligned representable offset.
(push) (assert (valid-word w)) (assert (not (valid-offset (decode w)))) (check-sat) (pop)
; 2. Word round trip, no narrowing assumptions.
(push) (assert (valid-word w)) (assert (not (= (enc (decode w)) w))) (check-sat) (pop)
; 3. Offset round trip and non-null encoded word.
(push) (assert (valid-offset o)) (assert (not (and (valid-word (enc o)) (= (decode (enc o)) o)))) (check-sat) (pop)
; 4. Injectivity.
(push) (assert (and (valid-word w) (valid-word v) (not (= w v)))) (assert (= (decode w) (decode v))) (check-sat) (pop)
; 5. Subtraction-based check equivalent to widened endpoint comparison.
(push) (assert (and (valid-word w) (<= 0 cap) (<= cap SPAN) (> n 0)))
(assert (not (= (and (<= (decode w) cap) (<= n (- cap (decode w)))) (<= (+ (decode w) n) cap)))) (check-sat) (pop)
; 6. Accepted nonempty access ends within span, offset strictly inside capacity.
(push) (assert (and (valid-word w) (<= 0 cap) (<= cap SPAN) (> n 0) (<= (+ (decode w) n) cap)))
(assert (not (and (< (decode w) cap) (<= (+ (decode w) n) SPAN)))) (check-sat) (pop)
; 7. With a 4 GiB policy, any accepted nonempty access starts below 2^32.
(push) (assert (and (valid-word w) (<= 0 cap) (<= cap 4294967296) (> n 0) (<= (+ (decode w) n) cap)))
(assert (>= (decode w) 4294967296)) (check-sat) (pop)
; 8. Exact top word decodes to last aligned quantum, not one-past-end.
(push) (assert (= w U)) (assert (not (= (+ (decode w) 8) SPAN))) (check-sat) (pop)
; 9. Negative control: valid compressed word may lie beyond 4 GiB byte policy.
(push) (assert (valid-word w)) (assert (>= (decode w) 4294967296)) (check-sat) (pop)
; 10. Negative control: zero-size endpoint check alone admits one-past-end.
(push) (assert (and (valid-word w) (= cap (decode w)) (= n 0) (<= (+ (decode w) n) cap))) (check-sat) (pop)
; 11. Negative control: no bias would conflate offset zero and null.
(push) (assert (valid-offset o)) (assert (= (div o 8) 0)) (check-sat) (pop)
