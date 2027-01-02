# atto-source.java

**The direct, full-AOT Atto compiler for the JVM. It does not use Truffle.** It compiles Atto source to JVM classes before the program runs. Those classes become a Native Image or a jar.

| Question | Answer |
| --- | --- |
| Does it use Truffle? | **No.** Compiled programs contain no Truffle and no Atto interpreter |
| Does it use Graal? | **Only as a build tool.** GraalVM Native Image turns the classes into an executable. The jar path doesn't need GraalVM |
| Is it full AOT? | **Yes, for the Atto program.** Atto becomes JVM bytecode at build time. Native Image then compiles that to machine code, with no JIT when it runs |
| What about the jar? | Atto is still compiled ahead of time, but the JVM's normal JIT compiles hot bytecode while it runs |

The old Truffle interpreter is still in this repository. It belongs to the sibling, [atto-source.graal](https://github.com/atto-lang/atto-source.graal), and will be removed here once the direct compiler can replace it. The two split from one repository on 2026-12-31.

| | [**atto-source.graal**](https://github.com/atto-lang/atto-source.graal) | **atto-source.java** (this repo) |
| --- | --- | --- |
| How a program runs | Truffle interprets it, then Graal optimizes hot code while it runs | Compiled to JVM classes before it runs |
| Output | A Native Image containing the Atto runtime and Graal's optimizer | A Native Image of your program, or a jar |
| Best for | Full language coverage and long-running programs that benefit from run-time optimization | Native Image: CLIs and Lambda functions. Jar: long-running servers |
| Works today | Everything the Java backend runs on `main` | Direct class generation and a bounded scalar struct JAR target |
| Main gap | Guest JIT coverage is partial | Covers only part of the language |

**Use this repository** for programs that must start fast and use only the supported features. **Use [atto-source.graal](https://github.com/atto-lang/atto-source.graal)** for everything else.

## Current limits

- Direct entry points on `main` include `StaticNominalAotCompiler`, `ActorProgramAotCli` and `HttpRootAotCli`. Each accepts a subset. The former stack tip #4064 closed without merging. It is no longer the build reference.
- The default launcher can still use the inherited Truffle evaluator. New interpreter work belongs in [atto-source.graal](https://github.com/atto-lang/atto-source.graal). A launcher result cannot establish direct JVM compilation.
- General class-folder builds may need Atto runtime classes and native libraries. Only the closed struct target below promises a standalone JAR here.

## Closed struct programs

Run from the repository root on JDK 21 or newer. Supply a new destination file.

```sh
bash scripts/build-struct-aot.sh
java -cp target/struct-compiler dev.oreslang.compiler.StructAotCli input.atto guest.jar
java -Xint --limit-modules java.base -jar guest.jar
```

The compiler emits a JVM class with a static `long run()` and a main that prints the full result. It uses checked integer operations. The JAR contains only the class and its manifest. This path provides no Native Image or Truffle execution evidence.


### Closed struct scope

`A::make{}` constructs a fieldless value directly. `A::make()` selects a constructor. Populated brace forms follow declaration order. In one source file use a grouped `with` block, `define constructor on A with (int x)`, `define constructor on A(int x)` or `constructor (A)(int x): self`. Methods may use `define mtd on A read():int`. Detached declarations may precede the owner.

This subset requires a zero-argument integer main, immutable nonescaping struct locals, scalar fields or earlier nominal products, straight-line initialization or a single conditional or delegation, and scalar-returning methods. Explicit Option arguments are literals. Specialization is bounded to int and bool, one owner parameter and up to two method parameters. No heap identity, cross-file access, arbitrary effects or general object ABI is provided. Use the [shared execution cases](https://github.com/atto-lang/atto-platform-conformance/tree/main/fixtures/virtual-construction-v1) for qualification.

## iPhone and Android

The plan is to use [atto-source.llvm](https://github.com/atto-lang/atto-source.llvm) for both. This compiler could be an extra for Android only, later, for example to call Android APIs directly. Android can convert Java bytecode to its own format, but the runtime needs porting first: it uses virtual threads, which Android doesn't have, and a small native library. No work has started. See the [phone plan](https://github.com/atto-lang/atto-platform.mobile/blob/main/docs/IPHONE_ANDROID_PLAN.md).

## Build and run

Use Oracle GraalVM 25.3.4.1 to build this repository and its Native Images.

```sh
mvn -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java --enable-native-access=ALL-UNNAMED \
  -cp "target/classes:$(cat target/classpath.txt)" \
  dev.oreslang.launcher.OresMain examples/together.ores
```

That command runs a program with the Truffle interpreter, which is what `main` uses today. The direct entry point `dev.oreslang.compiler.HttpRootAotCli ENTRY.atto CLASS_DIRECTORY` compiles an HTTP server to classes. Run the tests with `mvn test`.

## Guest execution requirements

[Atto execution policy](https://github.com/atto-lang/atto-spec/pull/951) requires **full guest AOT** even during development and debugging. OresVM dispatches compiled entries. No Atto interpreter, first-use compilation or fallback is permitted. Reject unsupported paths before emitting executable code.

JIT may only optimize existing compiled paths or instrument authorized side effects such as logs and traces. Sealed images forbid both forms of JIT. Test the same artifact with JIT disabled first. Compare results, errors, application effects and cleanup after enabling and removing optional probes. Qualify guest and process zero-GC separately.

The direct compiler must meet these rules. The execution-mode decision of 2026-12-31 allows Truffle on the JVM backend, and that work belongs in atto-source.graal. A Native Image that packages the Truffle evaluator does not count as compiled output here.

**Dependency linkage and call dispatch are independent.** Static linkage includes a dependency in the image. Dynamic linkage binds an authenticated, ABI-compatible precompiled module before its initializers run. Either can use a fixed call target or select among admitted compiled targets at runtime. For example, a shared library can export one fixed function, and a static executable can use a vtable. Mixed linkage chooses per dependency. Sealed builds require static guest linkage but still permit closed dynamic dispatch. Neither choice authorizes runtime compilation or live rebinding. Only actors may upgrade under the separate generation protocol. See [package linkage](https://github.com/atto-lang/atto-spec/blob/main/language/package-linkage-profiles-v1.md).

Validate linked guest methods, including cold dispatch, resume and cleanup.

The parser, type and ownership checkers, actor runtime and standard library exist in both repositories and must stay identical for now. A change to shared code needs a matching pull request in the other repository.

## Naming and specification migration

This is the canonical [AttoLang backend repository](https://github.com/atto-lang/atto-source.java). Use `.atto` for portable AttoLang source and update local remotes to `https://github.com/atto-lang/atto-source.java.git`; do not use historical repository links or naming in new examples.

AttoLang (formerly Oreslang / ores-lang) uses `atto` as the canonical developer CLI and `attoc` as the compiler CLI where implemented. These are cross-backend naming targets, not a claim that this backend already installs both commands. Preserve verified historical executable, fixture and ABI identifiers until compatible replacements are independently tested. Record exact source head, actual executable names, supported help/version behavior, valid and invalid `.atto` inputs, and alias equivalence before certifying CLI parity.

- **Normative grammar and semantics:** [atto-spec](https://github.com/atto-lang/atto-spec). Check the current versioned contracts for ownership operations (`borrow!`, `take!`, `share!`, `copy!`, `copy!!`), implicit argument borrowing, `lt!` binders, `eq`/`neq` value equality, `susp` effects and file/module `define const`. These are *specification targets*, not claims of executable support in this backend.
- **Positive and negative guest execution evidence:** [atto-platform-conformance](https://github.com/atto-lang/atto-platform-conformance) and [atto-compilers-parity-testing](https://github.com/atto-lang/atto-compilers-parity-testing). Report `passed`, `failed`, `unsupported` or `not executed`, and pin exact compiler, source tree, target and toolchain.
- **Portable shared sources and target constraints:** [atto-common-source](https://github.com/atto-lang/atto-common-source) and [atto-target-profiles](https://github.com/atto-lang/atto-target-profiles). Keep backend-specific gaps explicit, and do not infer guest parity from host tests or zero-step CI runs.

## Ecosystem

- [AttoLang language organization](https://github.com/atto-lang)
- [Atto commercial infrastructure](https://github.com/atto-co)

## Repository ownership and contribution routing

**Belongs here:** Direct compilation of Atto to JVM classes, Native Images and jars built from those classes, Java host-library import admission, actor-owned heap/stack runtime and guest execution tests.

**Belongs elsewhere:** Truffle evaluator and Graal optimization work lives in atto-source.graal. Normative semantics live in atto-spec; portable .atto library source belongs in atto-common-source; LLVM/.NET/Rust/Wasm implementation must remain in their own backend repos.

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

Programs can import every file in the lock by its name in atto-common-source, for example
`import module dag from "atto.core/dag";` or `import module tcp_policy from "atto.core/net/tcp_policy";`.
Two names have an older module of this compiler too. `std.assert` and `atto.std/assert` give the shared module,
and `std/assert` the older one. The same holds for `compute`.
For extensions, variants and the lock format, see
[shared core, alloc and std source](https://github.com/atto-lang/atto-common-source/blob/main/docs/SHARED_STDLIB.md).
<!-- shared-stdlib:end -->

## Compiler threads

`--pthreads=N` sets how many threads the compiler itself may use, from 1 to 256. The default is 4. It can stand anywhere before a `--`. The output is the same for every N, and a bad count stops with `E_PTHREADS` and exit status 2. It does not change how many threads the compiled program uses.

It limits Native Image (`--parallelism=N`) in `build --list-native`. The other steps do their work on one thread, apart from the JVM's own threads. `--threads` is a different option: the threads of the program that runs.
