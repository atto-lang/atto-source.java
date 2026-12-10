; Abstract comparison: one global monotone issuer vs per-slot generations.
; Mathematical counters represent non-wrapping unsigned values. Two representative
; slots; issued counts all successful reservations in the global namespace.
; This proves an admission-horizon condition, not a native refinement relation.
(set-logic QF_LIA)
(declare-const limit Int)
(declare-const issued Int)
(declare-const r0 Int)
(declare-const r1 Int)
(declare-const a0 Bool)
(declare-const a1 Bool)
(declare-const fit Bool)
(declare-const selected Bool)
(assert (and (> limit 1) (<= 0 issued) (<= issued limit)
 (<= 0 r0) (<= 0 r1) (< r0 limit) (< r1 limit)
 (<= (+ r0 r1 (ite a0 1 0) (ite a1 1 0)) issued)
 (=> a0 (< (+ r0 1) limit)) (=> a1 (< (+ r1 1) limit))))
(define-fun global () Bool (and fit selected (< issued limit) (or (not a0) (not a1))))
(define-fun local () Bool (and fit selected (or (and (not a0) (< (+ r0 1) limit)) (and (not a1) (< (+ r1 1) limit)))))
; With two slots and global headroom, admission agrees; before the last token
; no per-slot retirement is possible.
(push)(assert (< issued limit))(assert (distinct global local))(check-sat)(pop)
(push)(assert (< issued (- limit 1)))(assert (>= (+ r0 1) limit))(check-sat)(pop)
(push)(assert (< issued (- limit 1)))(assert (>= (+ r1 1) limit))(check-sat)(pop)
; Rejections for missing selection, no capacity or both slots active agree at all horizons.
(push)(assert (or (not fit) (not selected) (and a0 a1)))(assert (or global local))(check-sat)(pop)
; No global admission after its terminal exhaustion.
(push)(assert (= issued limit))(assert global)(check-sat)(pop)
; No local admission when both free slots have retired.
(push)(assert (and (= (+ r0 1) limit) (= (+ r1 1) limit)))(assert local)(check-sat)(pop)
; Nonvacuity: both admit; global exhausted but local space remains; both admit
; when one slot retired and the other has headroom.
(push)(assert (= issued 0))(assert global)(assert local)(check-sat)(pop)
(push)(assert (= limit 4))(assert (= issued limit))(assert (= r0 3))(assert (= r1 1))(assert (not a0))(assert (not a1))(assert local)(assert (not global))(check-sat)(pop)
(push)(assert (= limit 4))(assert (= issued 3))(assert (= r0 3))(assert (= r1 0))(assert global)(assert local)(check-sat)(pop)
; One-slot ledger can deny the final global token even before global exhaustion.
(push)(assert (= limit 4))(assert (= issued 3))(assert (= r0 3))(assert (not a0))(assert fit)(assert selected)(assert (and (< issued limit) (not a0)))(assert (not (< (+ r0 1) limit)))(check-sat)(pop)
