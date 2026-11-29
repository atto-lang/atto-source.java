# AttoIndex Java emitter pilot

Owner-directed 1.0 gate: see atto-spec PR #400. This is an independently scoped pilot, not full `--index` integration.

`--index-facts source.atto workspace-unit-key` invokes strict parser, type and ownership checking, then emits one JSON unit to stdout. It does not run guest code or open SQLite. Host caller must provide a configuration fingerprint that pins the compiler, profile and dependencies, then wrap the unit in a generation-checked delta. Unit identity uses caller-supplied stable workspace key; callable IDs are unique names in the closed root module; local IDs are AST positions, not stable across arbitrary edits. Evidence is checked AST path, not source span. Fingerprints cover source and pilot version; compiler identity is a separate required configuration input.

Supported subset: closed scalar root functions, non-mutable bindings, literal/read/binary expressions, direct non-overloaded calls, and final returns. Unsupported AST forms reject the entire request rather than emit apparently complete facts. Call and interprocedural edges are MAY, not execution witnesses. This does not extract typed CFG/SSA, real source spans, actor/borrow facts or compiler proof evidence. No guest runtime dependency is introduced. Tests authored; compiler build and guest/target parity not yet verified.

## Canonical JSONL projection (draft)
`--index-facts-v1 SOURCE UNIT_KEY` writes atto-index-facts-v1 JSONL from the same strictly checked closed scalar AST pilot. Callable/parameter identities and conservative call adjacency use the shared v1 key convention. All functions are explicitly partial; positions are zero (unknown), and call arguments/guards, source locations, SSA and body facts are not exported in this projection. Do not use it for source-path queries or qualification. Full Java recorder and standard `--index` CLI integration remain pending.
