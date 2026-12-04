; Reference model for Java #1589 at 66a57eef192eb65060003454495347457c6acb11.
; This is an abstract admission model, not a proof of Java implementation or filesystem safety.
(set-logic QF_UF)
(declare-const declared Bool)
(declare-const manifest Bool)
(declare-const witness Bool)
(declare-const snapshot-match Bool)
(declare-const ordinary-valid Bool)
(declare-const shape-checked Bool)
; Current staged compiler has no executable declared-actor lowering.
(define-fun lowering-ready () Bool false)
(define-fun audit-ok () Bool (and declared manifest witness snapshot-match))
(define-fun compile-ok () Bool (and ordinary-valid (or (not declared) (and audit-ok lowering-ready))))
(define-fun cache-write () Bool compile-ok)
; All expected results are checked individually; SAT cases are non-vacuity/mutation witnesses.
; 1: Raw source map cannot admit a declared actor.
(push 1)
(assert (and declared (not manifest) compile-ok))
(check-sat)
(pop 1)
; 2: Valid static audit cannot authorize code generation.
(push 1)
(assert (and audit-ok compile-ok))
(check-sat)
(pop 1)
; 3: Shape metadata alone cannot authorize code generation.
(push 1)
(assert (and declared shape-checked compile-ok))
(check-sat)
(pop 1)
; 4: No cache write on declared actor path.
(push 1)
(assert (and declared cache-write))
(check-sat)
(pop 1)
; 5: Stale snapshot cannot receive valid audit metadata.
(push 1)
(assert (and (not snapshot-match) audit-ok))
(check-sat)
(pop 1)
; 6: Ordinary compilation remains possible.
(push 1)
(assert (and (not declared) ordinary-valid compile-ok cache-write))
(check-sat)
(pop 1)
; 7: Static declaration audit can succeed while compilation remains denied.
(push 1)
(assert (and audit-ok shape-checked (not compile-ok)))
(check-sat)
(pop 1)
; 8: Mutation: removing the lowering gate would authorize a declared actor.
(push 1)
(assert (and declared ordinary-valid audit-ok (not compile-ok)))
(check-sat)
(pop 1)
; 9: Mutation: omitting snapshot equality allows stale audit metadata.
(push 1)
(assert (and declared manifest witness (not snapshot-match) (not audit-ok)))
(check-sat)
(pop 1)
(exit)
