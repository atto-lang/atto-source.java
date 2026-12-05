; Reference of sequential ReplayWindow policy in stdlib/replay_stream.atto.
; Symbolic capacity, offset bound and relative modular indexing; no proof of compiler,
; actual Array operations, authorization, memory allocation, or concurrent execution.
(set-logic QF_LIA)
(declare-const cap Int)(declare-const floor Int)(declare-const next Int)
(declare-const sent Int)(declare-const ack Int)(declare-const count Int)
(declare-const end Int)(declare-const off Int)(declare-const maxread Int)
(declare-const baseidx Int)(declare-const x Int)(declare-const y Int)
(define-fun inv ((f Int)(n Int)(s Int)(a Int)) Bool
 (and (<= 1 cap) (<= cap 2097152) (<= 0 f) (<= f a) (<= a s) (<= s n)
      (<= n 2147483647) (<= (- n f) cap)))
(assert (inv floor next sent ack))
(define-fun admit () Bool (and (<= 1 count) (<= count 65536) (<= (+ next count) 2147483647) (<= (+ (- next ack) count) cap)))
(define-fun nn () Int (ite admit (+ next count) next))
(define-fun nf () Int (ite (> (- nn floor) cap) (- nn cap) floor))
(define-fun sendOK () Bool (and (<= sent end) (<= end next)))
(define-fun ackOK () Bool (and (<= ack end) (<= end sent)))
(define-fun readOK () Bool (and (<= 1 maxread) (<= maxread 65536) (<= floor off) (<= off next)))
(define-fun readCount () Int (ite (< maxread (- next off)) maxread (- next off)))
; For relative distances <=2*cap, fold base index plus distance, at most twice.
(define-fun ring ((d Int)) Int (let ((z (+ baseidx d))) (ite (< z cap) z (ite (< z (* 2 cap)) (- z cap) (- z (* 2 cap))))))
(define-fun relative () Bool (and (<= 0 baseidx) (< baseidx cap) (<= 0 x) (<= x (* 2 cap)) (<= 0 y) (<= y (* 2 cap))))
; append invariant inductive
(push)
(assert (not (inv nf nn sent ack)))
(check-sat)
(pop)
; successful append cannot evict unacknowledged bytes
(push)
(assert (and admit (> nf ack)))
(check-sat)
(pop)
; rejected append preserves offsets
(push)
(assert (and (not admit) (or (distinct nf floor) (distinct nn next))))
(check-sat)
(pop)
; append cannot advance more than capacity
(push)
(assert (and admit (> count cap)))
(check-sat)
(pop)
; send invariant inductive
(push)
(assert (and sendOK (not (inv floor next end ack))))
(check-sat)
(pop)
; ack invariant inductive
(push)
(assert (and ackOK (not (inv floor next sent end))))
(check-sat)
(pop)
; read count nonnegative and bounded
(push)
(assert (and readOK (or (< readCount 0) (> readCount maxread) (> (+ off readCount) next))))
(check-sat)
(pop)
; read at produced endpoint empty
(push)
(assert (and readOK (= off next) (distinct readCount 0)))
(check-sat)
(pop)
; read strictly before endpoint nonempty
(push)
(assert (and readOK (< off next) (<= readCount 0)))
(check-sat)
(pop)
; relative ring index range
(push)
(assert (and relative (or (< (ring x) 0) (>= (ring x) cap))))
(check-sat)
(pop)
; ring injective within any window of width cap
(push)
(assert (and relative (< x y) (< (- y x) cap) (= (ring x) (ring y))))
(check-sat)
(pop)
; append leaves relative indices in admitted span
(push)
(assert (and admit (> (- nn floor) (* 2 cap))))
(check-sat)
(pop)
; new write cannot alias another retained offset
(push)
(assert (and admit relative (<= (- nf floor) x) (< x (- nn floor)) (<= (- next floor) y) (< y (- nn floor)) (distinct x y) (= (ring x) (ring y))))
(check-sat)
(pop)
; capacity-one wrap reachable
(push)
(assert (and relative (= cap 1) (= x 0) (= y 1) (= (ring x) (ring y))))
(check-sat)
(pop)
; backpressure rejection reachable
(push)
(assert (and (= next cap) (= ack 0) (= count 1) (not admit)))
(check-sat)
(pop)
; append after ack can evict acknowledged data
(push)
(assert (and admit (> nf floor) (<= nf ack)))
(check-sat)
(pop)
; mutation missing credit guard evicts unacked data
(push)
(assert (and (<= 1 count) (<= count cap) (<= (+ next count) 2147483647) (> (- (+ next count) cap) ack)))
(check-sat)
(pop)
; mutation forward ack beyond sent breaks invariant
(push)
(assert (and (> end sent) (<= end next) (not (inv floor next sent end))))
(check-sat)
(pop)
; mutation no wrap creates invalid ring index
(push)
(assert (and relative (>= (+ baseidx x) cap)))
(check-sat)
(pop)
