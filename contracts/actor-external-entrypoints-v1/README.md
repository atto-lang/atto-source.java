# Actor receiver ingress (static stage)

AttoLang namespace-actor entrypoint spelling:

```atto
namespace foo;
pub define actor Foo as f;
mtd (Foo f) receive(ActorMail<int> mail): void { return; }
pub mtd (Foo f) bar(): void { return; }
```

The plain `mtd (Foo f) receive(ActorMail<T> mail)` is the mailbox handler
(atto-spec, `language/declared-actor-pipe-signatures-v1.md`). The earlier
`external mtd` marker is historical: atto-spec ruled it out on 2026-12-31
(`decisions/2026-12-31-open-surface-forms.md` Q10, conformance OSF-10), and
the parser rejects it with `E_HISTORICAL_FORM`. An attached `init` has no
spelling yet, so the static binder rejects `mtd (Foo f) init()`.
Receiver-first and legacy name-first method forms keep the same nominal
actor/arity selector.

`receive`: private, one `ActorMail<T>`, return void; mailbox delivery only.
This is the desired runtime restriction, **not evidence of runtime
implementation**.

This is a deliberately **static-only, non-executable** milestone on the
receiver-first namespace actor draft. TypeChecker continues to fail closed
until compiler-sealed actor context, spawn/mailbox ingress lowering and
cross-backend AOT/guest execution are proven. Legacy actor-body `receive`
remains accepted for migration compatibility, so the project-wide strict
requirement cannot be considered complete yet.

The test suite `ActorExternalEntrypointTest` covers positive parser/AST,
the rejected `external mtd` marker, negative binder shapes, duplicate
selectors, fabricated AST rejection,
cross-file namespace binding and execution denial. Run exact-head Maven
JUnit with nonzero steps; source code alone is **NOT EXECUTED** evidence.
