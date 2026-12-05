; Bounded reference proof for CycleSafeDisplay's iterator-before-read guard.
; This proves only the integer work-budget policy. The JUnit regression binds
; that policy to the production formatter and a hostile lazy collection.
(set-logic LIA)

(define-fun may-read ((nodes Int) (limit Int)) Bool
  (< nodes limit))

(define-fun after-read ((nodes Int)) Int
  (+ nodes 1))

; A container must not advance its iterator at or beyond the node limit.
(push)
(assert (exists ((nodes Int) (limit Int))
  (and (> limit 0) (>= nodes limit) (may-read nodes limit))))
(check-sat)
(pop)

; One admitted child read cannot cross beyond the exact limit.
(push)
(assert (exists ((nodes Int) (limit Int))
  (and (> limit 0) (may-read nodes limit)
       (> (after-read nodes) limit))))
(check-sat)
(pop)

; Starting with the root already charged, admitted child count is bounded.
(push)
(assert (exists ((children Int) (limit Int))
  (and (> limit 0) (>= children 0) (< children limit)
       (> (+ 1 children) limit))))
(check-sat)
(pop)

; At the production boundary, index 8191 must never be retrieved: the root
; plus indices 0..8190 have already consumed all 8192 nodes.
(push)
(assert (may-read 8192 8192))
(check-sat)
(pop)

; Boundary witnesses are intentionally satisfiable.
(push)
(assert (may-read 8191 8192))
(check-sat)
(pop)

(push)
(assert (= (after-read 8191) 8192))
(check-sat)
(pop)

(push)
(assert (not (may-read 8192 8192)))
(check-sat)
(pop)

(push)
(assert (= (+ 1 8191) 8192))
(check-sat)
(pop)

; Inductive bound for each atomic charge, including depth-truncated visits.
(push)
(declare-const n Int)
(declare-const limit Int)
(define-fun charged () Int (ite (may-read n limit) (+ n 1) n))
(assert (> limit 0))
(assert (<= 0 n limit))
(assert (or (< charged 0) (> charged limit)))
(check-sat)
(pop)
; A map key consuming the last node denies a subsequent value read.
(push)
(declare-const n Int)
(declare-const limit Int)
(assert (> limit 0))
(assert (= n (- limit 1)))
(assert (may-read (+ n 1) limit))
(check-sat)
(pop)
