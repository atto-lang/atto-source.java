# Declaration-level invalidation reference (fixed graph)

This is a portable planning reference for the finer-function code generation
option in docs/INCREMENTAL_COMPILATION_V1.md. It is not wired to the Java
compiler or a cache admission path. Inputs must be canonical resolved DeclIds,
complete typed edges and independently established change classifications.
An ABI edge includes interface, ownership, effect and actor-contract facts;
a body edge includes inlining, constant folding, specialization or another
embedded implementation dependency. A body-only classification is valid only
when all interface and binding facts have been independently proven unchanged.
A binding/negative lookup change or uncertain output is conservatively ABI+body.

An edited declaration requires both RECHECK and CODEGEN. A consumer of a
changed ABI requires both and signals unknown ABI+body downstream; a consumer
of a changed embedded body requires CODEGEN and signals body downstream.
Pure body-only changes do not invalidate ABI-only consumers. All signals are
monotone: each declaration acquires each of two bits at most once, hence the
queue processes at most 2|V| nonempty events, even with cycles. The final
state is closed under the two edge rules; induction on event insertions places
it within every closed superset of the seeds, proving leastness for this
fixed abstract graph. The full-scan oracle computes the same least fixed point
independently. Three-declaration exhaustive differential checks exercise
4,096 typed directed graphs and 64 edit combinations each. Four actual
mutations are checked; one explicit self-edge control complements the domain.

Important: graph extraction, negative lookup indexing, removed and newly
introduced declarations, graph/target/profile changes, artifact integrity,
actual codegen dependencies and compiler refinement are not established.
A real implementation must reject incomplete evidence or use conservative
file-level fallback. Do not use this model as authority for skipping actual
type checking, ownership admission, code generation or relinking. No native
execution or backend parity claim. Relink policy is a separate contract.
