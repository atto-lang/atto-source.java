> **AI agent instructions (organization-wide):** Before working on code, issues, or pull requests, read and follow the [organization `AGENTS.md`](https://github.com/atto-lang/.github/blob/main/AGENTS.md), including its **merge-first stealth-development policy**. Honor any repository-local `AGENTS.md`, explicit holds, and GitHub-enforced rules.

# atto-source.java

## Guest execution requirements

[Atto execution policy](https://github.com/atto-lang/atto-spec/pull/951) requires **full guest AOT** even during development and debugging. OresVM dispatches compiled entries. No Atto interpreter, first-use compilation or fallback is permitted. Reject unsupported paths before emitting executable code.

JIT may only optimize existing compiled paths or instrument authorized side effects such as logs and traces. Sealed images forbid both forms of JIT. Test the same artifact with JIT disabled first. Compare results, errors, application effects and cleanup after enabling and removing optional probes. Qualify guest and process zero-GC separately.

**Dependency linkage and call dispatch are independent.** Static linkage includes a dependency in the image. Dynamic linkage binds an authenticated, ABI-compatible precompiled module before its initializers run. Either can use a fixed call target or select among admitted compiled targets at runtime. For example, a shared library can export one fixed function, and a static executable can use a vtable. Mixed linkage chooses per dependency. Sealed builds require static guest linkage but still permit closed dynamic dispatch. Neither choice authorizes runtime compilation or live rebinding. Only actors may upgrade under the separate generation protocol. See [package linkage](https://github.com/atto-lang/atto-spec/blob/main/language/package-linkage-profiles-v1.md).

Validate linked guest methods, including cold dispatch, resume and cleanup. A Native Image packaging a Truffle evaluator cannot qualify. Treat interpreter-based experiments below as historical implementation evidence only.


AttoLang compiler and actor runtime targeting the JVM, GraalVM, and GraalVM Native Image AOT.

## Naming and specification migration

This is the canonical [AttoLang backend repository](https://github.com/atto-lang/atto-source.java). Use `.atto` for portable AttoLang source and update local remotes to `https://github.com/atto-lang/atto-source.java.git`; do not use historical repository links or naming in new examples.

AttoLang (formerly Oreslang / ores-lang) uses `atto` as the canonical developer CLI and `attoc` as the compiler CLI where implemented. These are cross-backend naming targets, not a claim that this backend already installs both commands. Preserve verified historical executable, fixture and ABI identifiers until compatible replacements are independently tested. Record exact source head, actual executable names, supported help/version behavior, valid and invalid `.atto` inputs, and alias equivalence before certifying CLI parity.

- **Normative grammar and semantics:** [atto-spec](https://github.com/atto-lang/atto-spec). Check the current versioned contracts for ownership operations (`borrow!`, `take!`, `share!`, `copy!`, `copy!!`), implicit argument borrowing, `lt!` binders, `eq`/`neq` value equality, `susp` effects and file/module `define const`. These are *specification targets*, not claims of executable support in this backend.
- **Positive and negative guest execution evidence:** [atto-platform-conformance](https://github.com/atto-lang/atto-platform-conformance) and [atto-compilers-parity-testing](https://github.com/atto-lang/atto-compilers-parity-testing). Report `passed`, `failed`, `unsupported` or `not executed`, and pin exact compiler, source tree, target and toolchain.
- **Portable shared sources and target constraints:** [atto-common-source](https://github.com/atto-lang/atto-common-source) and [atto-target-profiles](https://github.com/atto-lang/atto-target-profiles). Keep backend-specific gaps explicit, and do not infer guest parity from host tests or zero-step CI runs.

## Scope

This repository is intended to host the Java/GraalVM compiler backend, actor runtime integration, and supporting build and conformance tooling.

## Status

Repository initialization and implementation status should be checked against the source tree and CI. This README describes the intended scope and does not assert that every feature is implemented.

## Ecosystem

- [AttoLang language organization](https://github.com/atto-lang)
- [Atto commercial infrastructure](https://github.com/atto-co)

## Development

See the repository's source tree, workflows, and contribution documentation for verified build and test instructions. Do not assume cross-backend parity without executed conformance results.

## Repository ownership and contribution routing

**Belongs here:** Java/GraalVM compiler, JVM execution, Graal Native Image AOT path, Java host-library import admission, actor-owned heap/stack runtime and guest execution tests.

**Belongs elsewhere:** Normative semantics live in atto-spec; portable .atto library source belongs in atto-common-source; LLVM/.NET/Rust/Wasm implementation must remain in their own backend repos.

**Security and portability boundary:** Host Java/Graal library calls require explicit capabilities, ownership and lifetime fencing. Native Image compilation or Epsilon host smoke alone is not proof of zero GC, isolation or guest-level parity.

AttoLang is the canonical project identity. Use `.atto` source, `atto-*` package and repository names, and the active AttoLang CLI contract for current documentation. Do not duplicate normative semantics from [atto-spec](https://github.com/atto-lang/atto-spec).

**Evidence gate:** record exact compiler/runtime head and tree, target/toolchain, nonzero executed steps, positive and negative guest results, and explicit passed/failed/unsupported/not-executed states. Host-only CI and `steps=[]` do not establish guest support. README scope is not a feature-completeness claim.


## Zero-GC execution options

See [zero-GC options and qualification gates](docs/ZERO_GC_OPTIONS.md) for host versus guest collection, AOT, large external regions and evidence requirements (TARGET / NOT_EXECUTED).

<!-- shared-stdlib:begin -->
## Shared core, alloc and std source

Portable library code for this compiler is maintained once in
[atto-lang/atto-common-source/stdlib](https://github.com/atto-lang/atto-common-source/tree/main/stdlib)
and shared by every `atto-source.*` compiler. The target is that 50–80% of this
repository's `core`, `alloc` and `std` code comes from there
([plan](https://github.com/atto-lang/atto-common-source/blob/main/docs/STDLIB_SHARING_PLAN_V1.md)).

* **Write new portable library code in atto-common-source, not here.** That covers
  algorithms, data structures, policies, codecs and checked arithmetic written in Atto.
  This repository keeps only compiler-specific code: compiler primitive bindings,
  runtime adapters, backend-only exports (an `extension`) and workarounds for a
  language feature this compiler lacks (a `variant_reason` naming the feature).
* **Files listed in [`vendor/atto-stdlib/lock.json`](vendor/atto-stdlib/lock.json) are
  pinned copies.** Fix them in atto-common-source, then update the pin. CI rejects
  local edits to them.
* Before adding a library file, check whether atto-common-source already has it.
  Never copy a library file from another compiler. Move it to atto-common-source instead.

```sh
T=../atto-common-source/tools/atto-stdlib/Cargo.toml
cargo run -q --manifest-path "$T" -- --compiler . sync --upstream ../atto-common-source --revision <common-commit>
cargo run -q --manifest-path "$T" -- --compiler . check --upstream ../atto-common-source
cargo run -q --manifest-path "$T" -- --compiler . ratio --list 20   # shared fraction and largest local files
```

Pinned at atto-common-source `34d0d9dc`: 40 shared units, 27.3% of library code lines.
For extensions, variants and the lock format, see
[shared core, alloc and std source](https://github.com/atto-lang/atto-common-source/blob/main/docs/SHARED_STDLIB.md).
<!-- shared-stdlib:end -->

### Check ownership syntax during migration

Run `--check-parameter-syntax file.atto [more.atto ...]` through the Java launcher before the normal build. The command parses each listed file, stops on the first failure and emits no guest code. Pass all first-party source paths explicitly. Imported packages keep their own migration schedule.

Use plain, `mut`, `rebind` or `rebind mut` parameters. Place ownership operators in expressions such as `write(borrow! box)`. The checker reports `E_OWNERSHIP_FORMAL` for operators in ordinary parameter lists. Local rebinding is checked for syntax only. Continue running type checking and guest tests to verify the actual permissions and lifetimes. Existing compatibility entry points retain their grammar.
