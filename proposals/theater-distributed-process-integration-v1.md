# Java distributed Theater integration slice

DRAFT / NOT_EXECUTED. Integration work queue, not a replacement for [ProxyActor #586](https://github.com/atto-lang/atto-source.java/pull/586), authenticated IPC handoff [#1036](https://github.com/atto-lang/atto-source.java/pull/1036), existing HTTP/NIO actor implementation or [Theater #853](https://github.com/atto-lang/atto-spec/pull/853). Reconcile current-main implementation and open competing patches before changing code; keep their unique tests.

## Runtime composition

Bind existing service discovery and endpoint incarnation to the shared routing reference [#443](https://github.com/atto-lang/atto-common-source/pull/443). Selection remains advisory; final runtime mailbox admission revalidates authorization, generation, readiness and resource credits. Reuse existing Proxy codec, typed receive/reply and NIO scheduler; use explicit asynchronous suspension and owning-carrier continuation reentry. Do not allocate one blocking carrier per connection or use reflection-dependent dispatch in sealed guest AOT. No implicit actor construction, shared guest backing across isolated domains, or control-plane authorization from a route hint.

Implementation order: map authoritative adapter seams on current main; compose one independent process service and a client using existing typed Proxy contract; add two independently serving ingress processes; add bounded overload, cancellation, drain and restart tests; add cross-backend fixtures through independent conformance. Use existing nominal codec/version rules and do not invent new wire bytes.

## Required qualification

Compile positive and negative guest fixtures, launch independent Java processes, verify bidirectional typed request/reply and explicit non-admission, stop one ingress during synthetic traffic, and demonstrate survivor service. Restart worker with a fresh incarnation and re-resolve; no stale admission. Under saturation ensure message/byte/operation credits settle once. Keep admitted vs executed vs unknown distinct. Test JVM and supported Graal Native Image/AOT profiles; host-only tests do not certify guest code. Mixed LLVM peer must be tested in both directions with exact artifacts and bounded cleanup. Do not promote until code, actual stepful evidence and overlap review exist.
