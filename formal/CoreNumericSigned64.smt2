; Reference of numeric min/max/clamp and bitwise XOR, signed i64.
; Mathematical/bitvector functions only; not a guest lowering proof.
(set-logic QF_BV)
(declare-const v (_ BitVec 64))
(declare-const l (_ BitVec 64))
(declare-const h (_ BitVec 64))
(define-fun mn () (_ BitVec 64) (ite (bvslt l h) l h))
(define-fun mx () (_ BitVec 64) (ite (bvsgt l h) l h))
(define-fun cl () (_ BitVec 64) (ite (bvsgt l h) l (ite (bvslt v l) l (ite (bvsgt v h) h v))))
(define-fun xx () (_ BitVec 64) (bvor (bvand l (bvnot h)) (bvand (bvnot l) h)))
; min selects an operand and is <= both.
(push)
(assert (or (and (distinct mn l) (distinct mn h)) (bvsgt mn l) (bvsgt mn h)))
(check-sat)
(pop)
; max selects an operand and is >= both.
(push)
(assert (or (and (distinct mx l) (distinct mx h)) (bvslt mx l) (bvslt mx h)))
(check-sat)
(pop)
; ordered interval clamp preserves bounds.
(push)
(assert (and (bvsle l h) (or (bvslt cl l) (bvsgt cl h))))
(check-sat)
(pop)
; ordered in-range input is unchanged.
(push)
(assert (and (bvsle l v) (bvsle v h) (distinct cl v)))
(check-sat)
(pop)
; reversed interval returns lower exactly (historic policy).
(push)
(assert (and (bvsgt l h) (distinct cl l)))
(check-sat)
(pop)
; two's complement xor identity, including both sign bits.
(push)
(assert (distinct xx (bvxor l h)))
(check-sat)
(pop)
; unsigned comparison as min is a real counterexample.
(push)
(assert (distinct mn (ite (bvult l h) l h)))
(check-sat)
(pop)
; omitting reversed bound guard is a real counterexample.
(push)
(assert (and (bvsgt l h) (distinct cl (ite (bvslt v l) l (ite (bvsgt v h) h v)))))
(check-sat)
(pop)
; replacing XOR with OR is a real counterexample.
(push)
(assert (distinct xx (bvor l h)))
(check-sat)
(pop)
; nonvacuity: signed minimum/maximum endpoints and in-range zero.
(push)
(assert (and (= l #x8000000000000000) (= h #x7fffffffffffffff) (= v #x0000000000000000) (= cl v)))
(check-sat)
(pop)
