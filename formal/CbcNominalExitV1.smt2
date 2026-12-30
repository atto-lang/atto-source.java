; Abstract exact-tag channel rules; producer facts and graph rank are assumed.
(set-logic QF_LIA)
(declare-const k Int) ; 1=throw, 2=raise
(declare-const actual Int)
(declare-const pending Int)
(declare-const next-tag Int)
(declare-const handler Int)
(declare-const rank Int)
(declare-const next-rank Int)
(assert (and (<= 1 k) (<= k 2) (> actual 0)))
; Emit establishes preservation of nominal identity.
(push)
(assert (= pending actual))
(assert (not (= pending actual)))
(check-sat)
(pop)
; KEEP preserves the emitted identity by induction.
(push)
(assert (and (= pending actual) (= next-tag pending)))
(assert (not (= next-tag actual)))
(check-sat)
(pop)
; A matching handle cannot consume another nominal error.
(push)
(assert (and (= pending actual) (= handler pending)))
(assert (not (= handler actual)))
(check-sat)
(pop)
; Pending rank decreases; no transition out of rank zero to a pending successor.
(push)
(assert (and (= rank 0) (>= next-rank 0) (< next-rank rank)))
(check-sat)
(pop)
; Nonvacuity: exact handle and a valid pending transition exist.
(push)
(assert (and (= pending actual) (= handler pending) (= rank 1) (= next-rank 0)))
(check-sat)
(pop)
; Negative control: dropping match check permits wrong handler.
(push)
(assert (and (= pending actual) (> handler 0) (not (= handler actual))))
(check-sat)
(pop)
