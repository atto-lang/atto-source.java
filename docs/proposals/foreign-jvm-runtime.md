# Draft: jvm foreign runtime contract

Status: design proposal; depends on statically resolved foreign imports. No runtime implementation claimed.

## Semantics

- Use opaque actor-affine foreign handles by default; forbid implicit cross-actor transfer and unchecked aliasing. Explicit trusted contracts are required for shared objects; foreign code can retain references, so do not infer borrow safety.
- Adapt CompletionStage/CompletableFuture to Atto Future with exactly-once completion, scheduler-safe resumption, and explicit cancellation propagation where supported. Handle completion-before-registration and cancellation races.
- Map ordinary foreign exceptions to Atto Error with cause; preserve Atto panic/raise/throw distinctions and supervisor routing. Do not swallow fatal runtime failures.
- Route blocking calls through bounded blocking execution with backpressure; preserve thread affinity where required.
- Foreign libraries are trusted in-process code, not a permission sandbox. Reject unsupported permission guarantees or require isolation. Account for foreign GC allocations.
- Require GraalVM Native Image reachability validation; reject unsupported dynamic loading/code generation for AOT targets.

## Acceptance gates

Run real foreign fixtures for synchronous return, exception, async success/failure, cancellation race, duplicate completion, actor teardown, blocking saturation and scheduler progress. Negative compile tests for foreign handle transfer and invalid lifetime. Verify native executable behavior, not merely compilation. Model completion/cancellation/teardown state machine and check at-most-once resume and no resume after teardown; report model bounds and assumptions. Share fixtures and diagnostics with sibling backend and platform conformance.

## Unsafe boundary integration

Unsafe does not waive actor isolation or permission checks. Foreign references remain non-Sendable by default. Safe wrapper authors must establish a sound contract. Test closure boundaries, foreign reference escape, and cancellation/teardown races. See atto-lang/atto-spec#589 and atto-lang/atto-platform-conformance#1593.
