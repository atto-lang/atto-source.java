; Abstract Java-style ordinary/source cleanup ledger, arbitrary finite capacity.
; qo/qs = queued ordinary/source; c = executing callback; rel = external release;
; bad = permanently quarantined failed releases; done = successful terminal releases.
; No per-receipt identity, memory order, scheduler, callback progress or physical heap proof.
(set-logic ALL)
(declare-datatypes ((S 0)) (((mk (qo Int) (qs Int) (c Int) (rel Int) (bad Int) (done Int) (issued Int) (ordinary Bool) (sealed Bool)))))
(declare-const cap Int)
(declare-const a S)
(declare-const b S)
(define-fun debt ((s S)) Int (+ (qo s) (qs s) (c s) (rel s) (bad s)))
(define-fun ready ((s S)) Bool (and (sealed s) (= (debt s) 0)))
(define-fun rank ((s S)) Int (+ (* 3 (+ (qo s) (qs s))) (* 2 (c s)) (rel s)))
(define-fun admit ((s S) (source Bool)) Bool
 (and (not (sealed s)) (= (bad s) 0) (< (debt s) cap) (or source (not (ordinary s)))))
(define-fun inv ((s S)) Bool
 (and (> cap 0) (>= (qo s) 0) (>= (qs s) 0) (>= (c s) 0) (>= (rel s) 0) (>= (bad s) 0) (>= (done s) 0)
      (= (issued s) (+ (debt s) (done s))) (<= (debt s) cap) (=> (sealed s) (ordinary s))))
(define-fun step ((s S) (t S)) Bool
 (or
  ; Admit either lane, if authorized.
  (and (admit s false) (= t (mk (+ (qo s) 1) (qs s) (c s) (rel s) (bad s) (done s) (+ (issued s) 1) (ordinary s) (sealed s))))
  (and (admit s true) (= t (mk (qo s) (+ (qs s) 1) (c s) (rel s) (bad s) (done s) (+ (issued s) 1) (ordinary s) (sealed s))))
  ; Ordinary callback may begin only before ordinary STOP and quarantine.
  (and (> (qo s) 0) (not (ordinary s)) (= (bad s) 0) (= t (mk (- (qo s) 1) (qs s) (+ (c s) 1) (rel s) (bad s) (done s) (issued s) (ordinary s) (sealed s))))
  ; Already admitted source cleanup may run even after ordinary STOP/failure, until all sealed.
  (and (> (qs s) 0) (not (sealed s)) (= t (mk (qo s) (- (qs s) 1) (+ (c s) 1) (rel s) (bad s) (done s) (issued s) (ordinary s) (sealed s))))
  ; Discard queued receipts without invoking callbacks (including cancellation).
  (and (> (qo s) 0) (= t (mk (- (qo s) 1) (qs s) (c s) (+ (rel s) 1) (bad s) (done s) (issued s) (ordinary s) (sealed s))))
  (and (> (qs s) 0) (= t (mk (qo s) (- (qs s) 1) (c s) (+ (rel s) 1) (bad s) (done s) (issued s) (ordinary s) (sealed s))))
  ; Physical callback exit retains credit through external release.
  (and (> (c s) 0) (= t (mk (qo s) (qs s) (- (c s) 1) (+ (rel s) 1) (bad s) (done s) (issued s) (ordinary s) (sealed s))))
  ; Only confirmed release returns capacity. Failure is absorbing debt.
  (and (> (rel s) 0) (= t (mk (qo s) (qs s) (c s) (- (rel s) 1) (bad s) (+ (done s) 1) (issued s) (ordinary s) (sealed s))))
  (and (> (rel s) 0) (= t (mk (qo s) (qs s) (c s) (- (rel s) 1) (+ (bad s) 1) (done s) (issued s) (ordinary s) (sealed s))))
  (and (not (ordinary s)) (= t (mk (qo s) (qs s) (c s) (rel s) (bad s) (done s) (issued s) true (sealed s))))
  (and (not (sealed s)) (= t (mk (qo s) (qs s) (c s) (rel s) (bad s) (done s) (issued s) true true)))))
; Inductive safety, not a fairness or eventual-release theorem.
(push) (assert (> cap 0)) (assert (not (inv (mk 0 0 0 0 0 0 0 false false)))) (check-sat) (pop)
(push) (assert (inv a)) (assert (step a b)) (assert (not (inv b))) (check-sat) (pop)
(push) (assert (inv a)) (assert (step a b)) (assert (< (bad b) (bad a))) (check-sat) (pop)
(push) (assert (inv a)) (assert (> (bad a) 0)) (assert (or (ready a) (admit a false) (admit a true))) (check-sat) (pop)
(push) (assert (inv a)) (assert (step a b)) (assert (sealed a)) (assert (or (not (sealed b)) (> (issued b) (issued a)) (>= (rank b) (rank a)))) (check-sat) (pop)
(push) (assert (inv a)) (assert (step a b)) (assert (ordinary a)) (assert (or (not (ordinary b)) (> (qo b) (qo a)))) (check-sat) (pop)
(push) (assert (inv a)) (assert (step a b)) (assert (ready a)) (assert (not (ready b))) (check-sat) (pop)
(push) (assert (inv a)) (assert (step a b)) (assert (> (bad b) (bad a))) (assert (distinct (debt b) (debt a))) (check-sat) (pop)
; Positive witnesses and counterexample controls (SAT).
(push) (assert (inv a)) (assert (ordinary a)) (assert (admit a true)) (assert (not (admit a false))) (check-sat) (pop)
(push) (assert (inv a)) (assert (step a b)) (assert (> (bad a) 0)) (assert (> (c b) (c a))) (check-sat) (pop)
(push) (assert (inv a)) (assert (step a b)) (assert (sealed a)) (assert (ready b)) (check-sat) (pop)
(push) (assert (inv a)) (assert (sealed a)) (assert (> (bad a) 0)) (assert (= (rank a) 0)) (assert (not (ready a))) (check-sat) (pop)
; Incorrectly dropping failed credit at release gives a conservation violation.
(push) (assert (inv a)) (assert (> (rel a) 0)) (assert (not (inv (mk (qo a) (qs a) (c a) (- (rel a) 1) (bad a) (done a) (issued a) (ordinary a) (sealed a))))) (check-sat) (pop)
; Incorrectly ignoring failed debt in readiness can certify non-quiescence.
(push) (assert (inv a)) (assert (sealed a)) (assert (= (+ (qo a) (qs a) (c a) (rel a)) 0)) (assert (> (bad a) 0)) (assert (not (ready a))) (check-sat) (pop)
