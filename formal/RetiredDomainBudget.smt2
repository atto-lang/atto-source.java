; Reference policy for bounded retirement maintenance, not implementation or time proof.
(set-logic QF_LIA)
(declare-const budget Int)
(declare-const retry Int)
(declare-const weak Int)
(declare-const retired Int)
(declare-const remaining Int)
(declare-const stale Int)
(declare-const live Int)
(declare-const domains Int)
(declare-const rank Int)
(define-fun reserved () Int (div budget 4))
(assert (and (<= 4 budget) (<= budget 4096) (<= 0 retry) (<= retry reserved)
             (<= 0 weak) (<= (+ retry weak) (- budget reserved))
             (= remaining (- budget retry weak))
             (<= 0 retired) (<= retired remaining)
             (<= 0 stale) (<= 0 live) (<= (+ stale live) retired)
             (<= 1 domains) (<= 0 rank) (< rank domains)))
; At least a quarter remains for deferred retirement when queued at entry.
(push)(assert (< remaining reserved))(check-sat)(pop)
; Every charged inspection stays within the periodic budget.
(push)(assert (> (+ retry weak retired) budget))(check-sat)(pop)
; Stale events must also fit inside the remaining charged budget.
(push)(assert (> (+ retry weak stale live) budget))(check-sat)(pop)
; Single domain visit has the current-main 32-entry quantum.
(push)(declare-const visit Int)(assert (and (<= 0 visit) (<= visit retired) (<= visit 32)))(assert (> visit 32))(check-sat)(pop)
; FIFO rotation of an existing non-head ticket decreases its rank by one.
(push)(assert (> rank 0))(assert (or (< (- rank 1) 0) (>= (- rank 1) rank)))(check-sat)(pop)
; With a stable nonempty queue and a positive visit, head service is possible.
(push)(assert (= budget 256))(assert (= retry 64))(assert (= weak 128))(assert (= retired 32))(assert (= rank 0))(check-sat)(pop)
; Mutation: uncharged stale events can make actual inspections exceed budget.
(push)(declare-const uncharged Int)(assert (> uncharged 0))(assert (> (+ retry weak retired uncharged) budget))(check-sat)(pop)
; Mutation: a single domain may consume the entire reserved slice without the per-domain cap.
(push)(assert (= budget 256))(assert (= retry 64))(assert (= weak 128))(assert (= retired remaining))(assert (> retired 32))(check-sat)(pop)
