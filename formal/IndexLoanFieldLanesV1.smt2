; Same-stride geometry only; callers must prove allocation, layout, origin, and live lifetime.
; Unbounded mathematical integers, with admitted physical geometry capped at 4 GiB.
(set-option :timeout 5000)
(set-logic QF_NIA)
(declare-const b Int)
(declare-const n Int)
(declare-const s Int)
(declare-const o Int)
(declare-const w Int)
(declare-const p Int)
(declare-const q Int)
(declare-const lo Int)
(declare-const hi Int)
(declare-const l Int)
(declare-const h Int)
(declare-const i Int)
(declare-const j Int)
(declare-const x Int)
(declare-const y Int)
(define-fun cap () Int 4294967296)
(define-fun layout () Bool (and (<= 0 b) (< 0 n) (< 0 s) (<= (+ b (* n s)) cap)
  (<= 0 o) (< 0 w) (<= (+ o w) s) (<= 0 p) (< 0 q) (<= (+ p q) s)))
(define-fun ranges () Bool (and (<= 0 lo) (< lo hi) (<= hi n) (<= 0 l) (< l h) (<= h n)))
(define-fun admitted () Bool (and layout ranges))
(define-fun inRanges () Bool (and (<= lo i) (< i hi) (<= l j) (< j h) (<= 0 x) (< x w) (<= 0 y) (< y q)))
(define-fun byteA () Int (+ b (* i s) o x))
(define-fun byteB () Int (+ b (* j s) p y))
(define-fun idxDisjoint () Bool (or (<= hi l) (<= h lo)))
(define-fun laneDisjoint () Bool (or (<= (+ o w) p) (<= (+ p q) o)))
(define-fun disjoint () Bool (or idxDisjoint laneDisjoint))
; Different element indices cannot alias. Both orders checked.
(push) (assert admitted) (assert inRanges) (assert (< i j)) (assert (= byteA byteB)) (check-sat) (pop)
(push) (assert admitted) (assert inRanges) (assert (> i j)) (assert (= byteA byteB)) (check-sat) (pop)
; Equal element indices cannot alias if lane extents are disjoint.
(push) (assert admitted) (assert inRanges) (assert (= i j)) (assert laneDisjoint) (assert (= byteA byteB)) (check-sat) (pop)
; Disjoint index intervals cannot share an index.
(push) (assert admitted) (assert inRanges) (assert (= i j)) (assert idxDisjoint) (check-sat) (pop)
; Constructive converse: common index and common lane byte are maxima of lower endpoints.
(define-fun k () Int (ite (>= lo l) lo l))
(define-fun z () Int (ite (>= o p) o p))
(push) (assert admitted) (assert (not disjoint))
(assert (not (and (<= lo k) (< k hi) (<= l k) (< k h) (<= o z) (< z (+ o w)) (<= p z) (< z (+ p q)))))
(check-sat) (pop)
; Each physical byte is inside the admitted address bound.
(push) (assert admitted) (assert inRanges) (assert (or (< byteA 0) (>= byteA cap))) (check-sat) (pop)
; Mutation controls: omitting lane bounds permits alias across different elements.
(push) (assert (= b 0)) (assert (= s 4)) (assert (= i 0)) (assert (= j 1))
(assert (= o 4)) (assert (= p 0)) (assert (= x 0)) (assert (= y 0)) (assert (= byteA byteB)) (check-sat) (pop)
; Omitting lane disjointness from the classification loses a valid separation.
(push) (assert admitted) (assert (not idxDisjoint)) (assert laneDisjoint) (check-sat) (pop)
; Omitting index disjointness loses another valid separation.
(push) (assert admitted) (assert idxDisjoint) (assert (not laneDisjoint)) (check-sat) (pop)
; Concrete overlap is possible and must not be accepted as disjoint.
(push) (assert admitted) (assert inRanges) (assert (not disjoint)) (assert (= byteA byteB)) (check-sat) (pop)
