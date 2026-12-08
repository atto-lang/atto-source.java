; Reference contract: a 2-slot FIFO transports exact integral source widths.
; Tags are mathematical provenance witnesses, not a proposed runtime ABI.
; Only int, i8, i16, i32, i64 modeled. 0 means unknown; int and i64 distinct.
; Contextual integer literals are admitted by range, nonliterals by exact width.
; No claims about alias resolution, compiler correspondence, concurrency or liveness.
(set-logic QF_LIA)
(declare-const width Int)
(declare-const count Int)
(declare-const tag0 Int)
(declare-const tag1 Int)
(declare-const val0 Int)
(declare-const val1 Int)
(declare-const source Int)
(declare-const value Int)
(declare-const literal Bool)
(declare-const annotation Int)
(declare-const op Int)
(define-fun valid-width ((w Int)) Bool (and (<= 1 w) (<= w 5)))
(define-fun fits ((v Int) (w Int)) Bool
 (or (and (= w 2) (<= -128 v) (<= v 127))
     (and (= w 3) (<= -32768 v) (<= v 32767))
     (and (= w 4) (<= -2147483648 v) (<= v 2147483647))
     (and (or (= w 1) (= w 5)) (<= -9223372036854775808 v) (<= v 9223372036854775807))))
(define-fun invariant ((n Int) (t0 Int) (t1 Int) (v0 Int) (v1 Int)) Bool
 (and (<= 0 n) (<= n 2)
      (=> (> n 0) (and (= t0 width) (fits v0 width)))
      (=> (> n 1) (and (= t1 width) (fits v1 width)))))
(assert (valid-width width))
(assert (invariant count tag0 tag1 val0 val1))
(assert (and (<= 0 source) (<= source 5) (<= 0 annotation) (<= annotation 5)))
(assert (or (= op 0) (= op 1)))
; 0 send, 1 read. Full/empty operations and mismatched widths are rejected.
(define-fun send () Bool (and (= op 0) (< count 2) (fits value width) (or literal (= source width))))
(define-fun read () Bool (and (= op 1) (> count 0) (or (= annotation 0) (= annotation width))))
(define-fun next-count () Int (+ count (ite send 1 0) (ite read (- 1) 0)))
(define-fun next-tag0 () Int (ite (and send (= count 0)) width (ite read tag1 tag0)))
(define-fun next-tag1 () Int (ite (and send (= count 1)) width tag1))
(define-fun next-val0 () Int (ite (and send (= count 0)) value (ite read val1 val0)))
(define-fun next-val1 () Int (ite (and send (= count 1)) value val1))
; 1: initialization, 2: inductive invariant.
(push)(assert (not (invariant 0 0 0 0 0)))(check-sat)(pop)
(push)(assert (not (invariant next-count next-tag0 next-tag1 next-val0 next-val1)))(check-sat)(pop)
; 3: admitted typed send has exact provenance.
(push)(assert (and send (not literal) (not (= source width))))(check-sat)(pop)
; 4: unknown nonliteral cannot acquire width by admission.
(push)(assert (and send (not literal) (= source 0)))(check-sat)(pop)
; 5: out-of-range contextual literals are rejected.
(push)(assert (and send literal (not (fits value width))))(check-sat)(pop)
; 6: read binder provenance and value fit, independent of annotation.
(push)(assert (and read (or (not (= tag0 width)) (not (fits val0 width)))))(check-sat)(pop)
; 7: explicit mismatched annotation cannot relabel payload.
(push)(assert (and read (not (= annotation 0)) (not (= annotation width))))(check-sat)(pop)
; 8: failure-atomic transition, including inactive cells.
(push)(assert (and (not send) (not read) (or (not (= next-count count)) (not (= next-tag0 tag0)) (not (= next-tag1 tag1)) (not (= next-val0 val0)) (not (= next-val1 val1)))))(check-sat)(pop)
; 9: FIFO preservation when a second value is sent.
(push)(assert (and send (= count 1) (or (not (= next-val0 val0)) (not (= next-val1 value)))))(check-sat)(pop)
; 10: FIFO preservation on reading a full queue.
(push)(assert (and read (= count 2) (or (not (= next-count 1)) (not (= next-val0 val1)) (not (= next-tag0 tag1)))))(check-sat)(pop)
; 11: capacity admission.
(push)(assert (or (and send (= count 2)) (and read (= count 0))))(check-sat)(pop)
; 12: actual typed admission is satisfiable.
(push)(assert (and (= width 2) (= source 2) (not literal) (= value 127) send))(check-sat)(pop)
; 13: literal specialization is satisfiable even with unknown source tag.
(push)(assert (and (= width 2) (= source 0) literal (= value -128) send))(check-sat)(pop)
; 14: erased-type-only write admits a wrong width despite representable value.
(push)(assert (and (= op 0) (< count 2) (= width 2) (= source 1) (not literal) (fits value width) (not send)))(check-sat)(pop)
; 15: erased-type-only read annotation could falsely relabel a valid payload.
(push)(assert (and (= op 1) (> count 0) (= width 2) (= annotation 1) (not read)))(check-sat)(pop)
; 16: legitimate read without explicit annotation is satisfiable.
(push)(assert (and (= op 1) (> count 0) (= annotation 0) read))(check-sat)(pop)

; An alias preserves exact element width or cannot be bound.
(declare-const alias-width Int)
(assert (valid-width alias-width))
(define-fun admits-alias () Bool (= alias-width width))
(define-fun alias-write () Bool
 (and (= op 0) (< count 2) (not literal) (= source alias-width) (fits value alias-width)))
; 17: an admitted alias cannot bypass the actual channel's write gate.
(push)
(assert (and admits-alias alias-write (not send)))
(check-sat)
(pop)
; 18: erasing width when binding aliases permits a reachable bad write.
(push)
(assert (and (= width 2) (= alias-width 1) (= count 0) (= value 128)
             alias-write (not (fits value width)) (not send)))
(check-sat)
(pop)
; 19: exact aliases permit ordinary writes at the signed boundary.
(push)
(assert (and (= width 2) (= count 0) (= value 127) admits-alias alias-write send))
(check-sat)
(pop)
; 20: successful exact aliases also preserve read-arm provenance.
(push)
(assert (and admits-alias read (distinct tag0 alias-width)))
(check-sat)
(pop)
