; Static scalar actor-contract signature reference, not compiler refinement.
; Identities are uninterpreted integers; scalar types: int=0,bool=1,void=2.
(set-logic QF_LIA)
(declare-const pkg Int)
(declare-const methodPkg Int)
(declare-const ns Int)
(declare-const methodNs Int)
(declare-const actor Int)
(declare-const methodActor Int)
(declare-const name Int)
(declare-const methodName Int)
(declare-const arity Int)
(declare-const methodArity Int)
(declare-const ret Int)
(declare-const methodRet Int)
(declare-const arg Int)
(declare-const methodArg Int)
(declare-const mut Bool)
(declare-const methodMut Bool)
(declare-const actorPublic Bool)
(declare-const contractPublic Bool)
(declare-const methodPublic Bool)
(declare-const actorContract Bool)
(declare-const duplicate Bool)
(declare-const structural Bool)
(declare-const consuming Bool)
(declare-const methodStructural Bool)
(declare-const methodConsuming Bool)
(declare-const bodyValid Bool)
(define-fun domain () Bool (and (<= 0 arg) (<= arg 1) (<= 0 methodArg) (<= methodArg 1) (<= 0 ret) (<= ret 2) (<= 0 methodRet) (<= methodRet 2) (<= 1 arity) (<= 1 methodArity)))
(define-fun identity () Bool (and (= pkg methodPkg) (= ns methodNs) (= actor methodActor) (= name methodName) (= arity methodArity)))
(define-fun shape () Bool (and domain actorContract methodPublic (or (not actorPublic) contractPublic) (not duplicate) (not structural) (not consuming) (not methodStructural) (not methodConsuming)))
(define-fun signature () Bool (and (= ret methodRet) (= arg methodArg) (= mut methodMut)))
(define-fun admitted () Bool (and identity shape signature))
; One arbitrary parameter position; full-list match requires this at every position.
; UNSAT: cross-package/namespace/actor/name/arity substitutions.
(push) (assert admitted) (assert (not identity)) (check-sat) (pop)
; UNSAT: type or mutability mismatch.
(push) (assert admitted) (assert (not signature)) (check-sat) (pop)
; UNSAT: ordinary contract, private method, or leaked private contract.
(push) (assert admitted) (assert (or (not actorContract) (not methodPublic) (and actorPublic (not contractPublic)))) (check-sat) (pop)
; UNSAT: duplicate slot or unsupported ownership metadata.
(push) (assert admitted) (assert (or duplicate structural consuming methodStructural methodConsuming)) (check-sat) (pop)
; SAT: positive admission is reachable; no vacuous proof.
(push) (assert admitted) (assert bodyValid) (check-sat) (pop)
; SAT: static signature admission cannot imply executable body validity.
(push) (assert admitted) (assert (not bodyValid)) (check-sat) (pop)
; SAT mutation controls: drop namespace, mutability, or uniqueness check.
(push) (assert (and shape signature (= pkg methodPkg) (= actor methodActor) (= name methodName) (= arity methodArity) (distinct ns methodNs))) (check-sat) (pop)
(push) (assert (and identity shape (= ret methodRet) (= arg methodArg) (distinct mut methodMut))) (check-sat) (pop)
(push) (assert (and identity signature domain actorContract methodPublic contractPublic (not structural) (not consuming) (not methodStructural) (not methodConsuming) duplicate)) (check-sat) (pop)
