; Portable sequential aggregate contract: unbounded mathematical integers.
; phase 0 running, 1 suspended, 2 retired. 64 is illustrative root charge.
; Pop assumes exact decomposition of the real stack into prefix and positive top.
; Other is the unchanged aggregate of any finite number of other invocations.
(set-logic QF_LIA)
(declare-const p Int)
(declare-const d Int)
(declare-const b Int)
(declare-const other Int)
(declare-const total Int)
(declare-const op Int)
(declare-const charge Int)
(declare-const prefix Int)
(define-fun inv ((phase Int) (depth Int) (bytes Int)) Bool
  (or (and (= phase 2) (= depth 0) (= bytes 0))
      (and (or (= phase 0) (= phase 1)) (>= depth 1)
           (>= bytes (+ 64 (- depth 1)))
           (=> (= depth 1) (= bytes 64)))))
(assert (inv p d b))
(assert (>= other 0))
(assert (= total (+ b other)))
(assert (and (>= op 0) (<= op 5)))
(assert (> charge 0))
; 0 push, 1 pop child, 2 suspend, 3 resume, 4 finish root, 5 cancel.
(define-fun admit () Bool
  (or (and (= op 0) (= p 0))
      (and (= op 1) (= p 0) (> d 1))
      (and (= op 2) (= p 0))
      (and (= op 3) (= p 1))
      (and (= op 4) (= p 0) (= d 1))
      (= op 5)))
(assert (=> (and (= op 1) admit)
  (and (inv 0 (- d 1) prefix) (= b (+ prefix charge)))))
(define-fun next-p () Int
  (ite (not admit) p (ite (= op 2) 1 (ite (= op 3) 0 (ite (>= op 4) 2 p)))))
(define-fun next-d () Int
  (ite (not admit) d (ite (= op 0) (+ d 1) (ite (= op 1) (- d 1) (ite (>= op 4) 0 d)))))
(define-fun next-b () Int
  (ite (not admit) b (ite (= op 0) (+ b charge) (ite (= op 1) prefix (ite (>= op 4) 0 b)))))
(define-fun delta () Int
  (ite (not admit) 0 (ite (= op 0) charge (ite (= op 1) (- charge) (ite (>= op 4) (- b) 0)))))
(define-fun next-total () Int (+ total delta))
; Base: newly admitted running root is a valid one-frame stack.
(push)
(assert (not (inv 0 1 64)))
(check-sat)
(pop)
; Inductive local validity and global conservation.
(push)
(assert (not (inv next-p next-d next-b)))
(check-sat)
(pop)
(push)
(assert (or (not (= next-total (+ other next-b))) (< next-total 0)))
(check-sat)
(pop)
; Rejection is a stutter, and suspend/resume preserve all charges/depth.
(push)
(assert (not admit))
(assert (or (not (= next-p p)) (not (= next-d d)) (not (= next-b b)) (not (= next-total total))))
(check-sat)
(pop)
(push)
(assert (and admit (or (= op 2) (= op 3))))
(assert (or (not (= next-b b)) (not (= next-d d)) (not (= next-total total))))
(check-sat)
(pop)
; Cancellation retires all selected frames, preserves sibling charge.
(push)
(assert (= op 5))
(assert (or (not (= next-p 2)) (not (= next-d 0)) (not (= next-b 0)) (not (= next-total other))))
(check-sat)
(pop)
; Finish with a live child and push/pop while suspended must be denied.
(push)
(assert (or (and (= op 4) (> d 1)) (and (= p 1) (or (= op 0) (= op 1)))))
(assert admit)
(check-sat)
(pop)
; Feasibility at arbitrary illustrative large depth, no fixed maximum.
(push)
(assert (and (= p 0) (= d 1000000) (= op 0) admit))
(check-sat)
(pop)
; Mutant: suspension drops charge from global accounting.
(push)
(assert (and (= op 2) admit))
(assert (not (= (- total b) (+ other next-b))))
(check-sat)
(pop)
; Mutant: cancel releases only one positive child instead of entire stack.
(push)
(assert (and (= op 5) (> d 1) (= b (+ prefix charge)) (inv 0 (- d 1) prefix)))
(assert (not (= (- total charge) other)))
(check-sat)
(pop)
; Mutant: cancel also releases sibling charge.
(push)
(assert (and (= op 5) (> other 0)))
(assert (not (= 0 next-total)))
(check-sat)
(pop)
