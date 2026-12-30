; Five-category ledger transition, arbitrary sequential histories by induction.
; Model of synchronized reserve/release at the local ledger boundary.
; Assumes callbacks are atomic: success updates the selected contribution exactly,
; failure leaves external contributions unchanged. Does not prove callback code,
; lock ordering, concurrent linearizability, object identity or Native AOT.
(set-logic QF_LIA)
(define-fun max64 () Int 9223372036854775807)
(declare-const limit Int)
(declare-const total Int)
(declare-const heap Int)
(declare-const mail Int)
(declare-const output Int)
(declare-const slice Int)
(declare-const shard Int)
(declare-const private Int)
(declare-const shared Int)
(declare-const k Int)
(declare-const bytes Int)
(declare-const reserve Bool)
(declare-const callback_ok Bool)
(define-fun used () Int (ite (= k 0) heap (ite (= k 1) mail (ite (= k 2) output (ite (= k 3) slice (ite (= k 4) shard 0))))))
(define-fun inv () Bool
 (and (<= 0 limit max64) (<= 0 total limit)
      (<= 0 heap total) (<= 0 mail total) (<= 0 output total) (<= 0 slice total) (<= 0 shard total)
      (= total (+ heap mail output slice shard)) (= private slice) (= shared (+ heap mail output shard))))
(assert inv)
(assert (and (<= 0 k 4) (<= (- 9223372036854775808) bytes max64)))
(define-fun legal () Bool (and (>= bytes 0) (ite reserve (<= bytes (- limit total)) (<= bytes used))))
(define-fun committed () Bool (and legal callback_ok))
(define-fun delta () Int (ite committed (ite reserve bytes (- bytes)) 0))
(define-fun n_heap () Int (+ heap (ite (= k 0) delta 0)))
(define-fun n_mail () Int (+ mail (ite (= k 1) delta 0)))
(define-fun n_output () Int (+ output (ite (= k 2) delta 0)))
(define-fun n_slice () Int (+ slice (ite (= k 3) delta 0)))
(define-fun n_shard () Int (+ shard (ite (= k 4) delta 0)))
(define-fun n_total () Int (+ total delta))
(define-fun n_private () Int (+ private (ite (= k 3) delta 0)))
(define-fun n_shared () Int (+ shared (ite (= k 3) 0 delta)))
(define-fun post () Bool
 (and (<= 0 n_total limit)
      (<= 0 n_heap n_total) (<= 0 n_mail n_total) (<= 0 n_output n_total) (<= 0 n_slice n_total) (<= 0 n_shard n_total)
      (= n_total (+ n_heap n_mail n_output n_slice n_shard)) (= n_private n_slice) (= n_shared (+ n_heap n_mail n_output n_shard))))
; Base case: empty ledger at any nonnegative limit.
(push)(assert (= total 0))(assert (or (distinct heap 0) (distinct mail 0) (distinct output 0) (distinct slice 0) (distinct shard 0) (distinct private 0) (distinct shared 0)))(check-sat)(pop)
; Inductive preservation for reserve/release including rejection.
(push)(assert (not post))(check-sat)(pop)
; Accepted arithmetic and remaining budget are signed-long representable.
(push)(assert (or (< (- limit total) 0) (> (- limit total) max64) (< n_total 0) (> n_total max64) (or (< n_heap 0) (> n_heap max64)) (or (< n_mail 0) (> n_mail max64)) (or (< n_output 0) (> n_output max64)) (or (< n_slice 0) (> n_slice max64)) (or (< n_shard 0) (> n_shard max64))))(check-sat)(pop)
; Invalid request or failed callback leaves all observable accounting unchanged.
(push)(assert (not committed))(assert (or (distinct n_total total) (distinct n_private private) (distinct n_shared shared) (distinct n_heap heap) (distinct n_mail mail) (distinct n_output output) (distinct n_slice slice) (distinct n_shard shard)))(check-sat)(pop)
; Non-target category frame property.
(push)(assert (or (and (distinct k 0) (distinct n_heap heap)) (and (distinct k 1) (distinct n_mail mail)) (and (distinct k 2) (distinct n_output output)) (and (distinct k 3) (distinct n_slice slice)) (and (distinct k 4) (distinct n_shard shard))))(check-sat)(pop)
; Reservation guard equivalent to mathematical capacity bound.
(push)(assert reserve)(assert (distinct legal (and (>= bytes 0) (<= (+ total bytes) limit))))(check-sat)(pop)
; Refund cannot exceed the selected category, including zero balance.
(push)(assert (and (not reserve) committed (> bytes used)))(check-sat)(pop)
; Feasible positive reserve at exact exhaustion.
(push)(assert (and reserve committed (> bytes 0) (= n_total limit)))(check-sat)(pop)
; Feasible positive refund.
(push)(assert (and (not reserve) committed (> bytes 0) (< n_total total)))(check-sat)(pop)
; Feasible callback failure despite legal positive request.
(push)(assert (and legal (not callback_ok) (> bytes 0)))(check-sat)(pop)
; Mutant: reserve against total limit rather than remaining.
(push)(assert (and reserve callback_ok (> bytes 0) (<= bytes limit) (> (+ total bytes) limit)))(check-sat)(pop)
; Mutant: refund against combined total rather than selected category.
(push)(assert (and (not reserve) callback_ok (> bytes used) (<= bytes total)))(check-sat)(pop)
; Mutant: publish ledger change despite failed callback.
(push)(assert (and legal (not callback_ok) (> bytes 0) (distinct (+ total (ite reserve bytes (- bytes))) n_total)))(check-sat)(pop)
; Mutant: slice charge is incorrectly routed to shared contribution.
(push)(assert (and (= k 3) reserve committed (> bytes 0) (distinct (+ shared delta) n_shared)))(check-sat)(pop)
