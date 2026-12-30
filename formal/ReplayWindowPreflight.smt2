; Sequential replay preflight reference: stdlib/replay_stream.atto.
; Models the validation loop and commit boundary, not compiler refinement,
; Array implementation, asynchronous faults, or concurrent mutation.
(set-logic QF_AUFLIA)
(declare-const cap Int)(declare-const floor Int)(declare-const next Int)
(declare-const sent Int)(declare-const ack Int)(declare-const count Int)
(declare-const generation Int)(declare-const request Int)
(declare-const i Int)(declare-const bad Int)(declare-const value Int)
(declare-const slots (Array Int Int))
(assert (and (<= 1 cap) (<= cap 2097152) (<= 0 floor) (<= floor ack)
             (<= ack sent) (<= sent next) (<= next 2147483647)
             (<= (- next floor) cap) (<= 1 generation)))
(define-fun generationOK () Bool (= request generation))
(define-fun countOK () Bool (and (<= 1 count) (<= count 65536)))
(define-fun boundsOK () Bool (<= next (- 2147483647 count)))
(define-fun creditOK () Bool (<= count (- cap (- next ack))))
(define-fun preflight () Bool (and generationOK countOK boundsOK creditOK))
(define-fun byteOK () Bool (and (<= 0 value) (<= value 255)))
; One arbitrary invalid-byte witness; the checked prefix must exclude it.
(define-fun scanInv ((p Int)) Bool (and (<= 0 p) (<= p count) (<= p bad) (< bad count)))
(define-fun scanStep () Bool (and preflight (scanInv i) (< i count)
                                  (=> (= i bad) (not byteOK)) byteOK))
; 1. Any continuing validation step preserves exclusion of the invalid witness.
(push)
(assert (and scanStep (not (scanInv (+ i 1)))))
(check-sat)
(pop)
; 2. Full scan completion is incompatible with any invalid witness.
(push)
(assert (scanInv count))
(check-sat)
(pop)
; 3. The scan fails at the witness, rather than passing into the write loop.
(push)
(assert (and preflight (scanInv i) (= i bad) (=> (= i bad) (not byteOK)) scanStep))
(check-sat)
(pop)
; 4. A stale request cannot enter preflight, even with valid size and credit.
(push)
(assert (and (distinct request generation) preflight))
(check-sat)
(pop)
; 5. Source's subtraction-based overflow guard suffices for every write offset.
(push)
(assert (and preflight (<= 0 i) (< i count)
             (or (< (+ next i) 0) (> (+ next i) 2147483647)
                 (> (+ next count) 2147483647))))
(check-sat)
(pop)
; 6. Credit arithmetic is bounded and nonnegative for admitted states.
(push)
(assert (or (< (- cap (- next ack)) 0) (> (- cap (- next ack)) cap)))
(check-sat)
(pop)
; 7. Rejected scan step has no slot writes in the abstract scan transition.
; This is a source-order assumption: only the second loop calls add/set.
(push)
(define-fun scanSlots () (Array Int Int) slots)
(assert (and preflight (not byteOK) (distinct scanSlots slots)))
(check-sat)
(pop)
; Mutation: skipping the final validation step admits an invalid final byte.
(push)
(assert (and preflight (= count 2) (= bad 1) (scanInv (- count 1))))
(check-sat)
(pop)
; Mutation: skipping generation validation admits a stale request.
(push)
(assert (and (distinct request generation) countOK boundsOK creditOK))
(check-sat)
(pop)
; Mutation: omitting the subtraction guard admits an overflowing append.
(push)
(assert (and generationOK countOK creditOK (> (+ next count) 2147483647)))
(check-sat)
(pop)
; Mutation: interleaving validation with writes can change slots before Err.
(push)
(assert (and preflight (= count 2) (= bad 1) (= i 0) byteOK
             (distinct (store slots 0 value) slots)))
(check-sat)
(pop)
; Control: valid byte scan advances one step before the later invalid witness.
(push)
(assert (and (= count 2) (= bad 1) (= i 0) scanStep (scanInv (+ i 1))))
(check-sat)
(pop)
