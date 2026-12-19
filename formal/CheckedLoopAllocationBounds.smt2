; Independent arithmetic contract for the fixed checked-loop qualification guest.
; Models integer sums, not Java bytecode, the allocator or native-image execution.
(set-logic QF_NIA)
(set-option :timeout 10000)
(declare-const n Int) ; number of ascending even terms, 0 through 64
(declare-const t Int) ; number of descending odd terms, 1 through 32
(assert (and (<= 0 n) (<= n 64) (<= 1 t) (<= t 32)))
(define-fun a () Int (* n (- n 1)))
(define-fun b () Int (* t (- 64 t)))
(define-fun value () Int (+ a b))
; Every possible result fits i32 (indeed 0..5056), even with independent n,t.
(push)
(assert (or (< value 0) (> value 5056)))
(check-sat) ; UNSAT
(pop)
; One complete measured window has 2^20 calls. The invariant generalizes
; to any count and sum in the stated interval; it does not assume one seed.
(declare-const k Int)
(declare-const s Int)
(push)
(assert (and (<= 0 k) (< k 1048576) (<= 0 s) (<= s (* 5056 k))))
(assert (or (< (+ s value) 0) (> (+ s value) (* 5056 (+ k 1)))))
(check-sat) ; UNSAT: inductive step
(pop)
(push)
(assert (and (<= 0 k) (<= k 1048576) (<= 0 s) (<= s (* 5056 k))))
(assert (> s 9223372036854775807))
(check-sat) ; UNSAT: signed i64 checksum overflow impossible
(pop)
; Non-vacuity and mutation witnesses.
(push)
(assert (= n 64)) (assert (= t 32)) (assert (= value 5056))
(check-sat) ; SAT: bound attained
(pop)
(push)
(assert (= k 1048576)) (assert (= s (* 5056 k)))
(assert (> s 2147483647))
(check-sat) ; SAT: replacing the long checksum with int is unsafe
(pop)
(declare-const e1 Int)
(declare-const e2 Int)
(push)
(assert (and (= e1 1) (= e2 (- 1)) (= (+ e1 e2) 0)))
(check-sat) ; SAT: checksum-only validation can miss two wrong outputs
(pop)
