# AttoLang project manifest

AttoLang projects define compiler/project configuration in the nearest
manifest. Its file name says what the package is:

| File | Package | Versions in `[dependencies]` |
| --- | --- | --- |
| `.atto.pkg.toml` | A library, which other packages can import | Exact |
| `.atto.toml`, or its other name `.atto.app.toml` | An app | Exact, or a range |
| `.atto.cli.toml` | A command | Exact |
| `.atto.daemon.toml` | A service | Exact |

The legacy `.oreslangc.cfg.toml` spelling remains supported
for existing Oreslang projects. The compiler searches upward from the entry
source file (or current working directory if no file is supplied) and uses
the first manifest found. If several exist **in the same directory**, it
rejects ambiguity rather than silently selecting a project root. The exception
is `.atto.pkg.toml`, which wins over an app, CLI or daemon next to it: building
several packages from one folder is not supported yet. Symbolic-link
manifests and malformed closer manifests fail closed instead of falling back
to a more distant root.

This is intentionally a project/compiler manifest: lighter than Maven's build
lifecycle, but more project-aware than a source-only compiler switch file.

## Supported v1 contract

```toml
schema_version = "1"

[project]
name = "my-atto-app"
version = "0.1.0"
root = "."

[source]
roots = ["src"]
import_paths = ["lib", "vendor"]

[entrypoints]
main = "src/main.atto"
```

All manifest filesystem paths are resolved relative to `[project].root`,
which itself is relative to the manifest directory unless absolute.

The current implementation intentionally rejects unsupported schema versions
and only assigns behavior to fields that the compiler/runtime actually
consumes. Additional compiler, target, profile, dependency, workspace, and
actor-policy sections should be added version-by-version rather than accepted
and silently ignored.

## Import resolution

Oreslang source identity remains filesystem/path based. The manifest does not
create a Java-style package namespace and source files do not need a top-level
`module` declaration.

Another package is imported by name, never by path: see [Packages](#packages).

Resolution order is:

1. `./foo` and `../foo`: only relative to the importing file.
2. `+src/foo`: relative to the project root. Absolute paths are rejected.
3. Bare path such as `pkg/http`: each `source.roots` entry in order.
4. Each `source.import_paths` entry in order.
5. Each `ORESLANG_PATH` entry in order.

For a path without an extension, the current canonical resolver tries the
exact file and then `.atto`, `.ores`, and `.java`. Canonical `.atto` entries
win suffix-shadowing conflicts even if they are nonregular or symlinked;
the bounded reader must reject invalid files rather than selecting a legacy
sibling. Explicit `.ores` paths remain supported.

Project-local roots intentionally precede ambient `ORESLANG_PATH` entries so
a developer machine cannot silently shadow a dependency pinned by the project.

## ORESLANG_PATH

`ORESLANG_PATH` is the ambient Oreslang import/search path. It is a list of
directories separated by the host OS path-list separator, exactly like
`PATH`:

```bash
# macOS / Linux
export ORESLANG_PATH="$HOME/.oreslang/lib:/opt/oreslang/lib"

# Windows PowerShell
$env:ORESLANG_PATH = 'C:\\oreslang\\lib;D:\\shared\\ores'
```

Relative entries are resolved from the compiler process working directory.
Empty entries are ignored and never mean the current directory; this avoids
accidental dependency injection from a leading/trailing separator or `::`.

The compiler records the resolved target for every loaded import and reuses
that exact mapping during static linking and runtime linking. Compilation and
execution therefore cannot disagree about which file a bare import names.

## Packages

A `[package]` table describes a package. The rules are
`language/package-dependencies-v1.md` in atto-spec.

```toml
[package]
name = "@acme.bar.app"
version = "1.0.0"

[dependencies]
"@acme.bar.baz" = { path = "../baz" }
"@acme.net.http" = "1.4.2"

[namespaces]
default = "src/lib.atto"
tools = "src/tools.atto"

[exports]
"public/tools" = "tools"
```

```atto
import tools from pkg '@acme.bar.baz';
import default as baz from pkg '@acme.bar.baz';
import module calculator from pkg '@acme.bar.baz/public/tools';
```

An app may write a range: `^1.4.2`, `~1.4.2` or `>=1.4.2 <3.0.0`. The build uses
the locked version and checks that it lies in the range. The app, CLI or daemon
that is built can also choose one version for every package that uses it:

```toml
[overrides]
"@acme.net.http" = "1.4.3"
```

A version dependency needs an `.atto.lock` next to the root manifest and a
vendored copy whose SHA-256 matches it. The compiler never downloads packages,
and it checks every package before it parses any of their sources.
`ORESLANG_PATH` and environment variables do not apply inside a dependency.

A namespace is one file. To publish other files, re-export from it:

```atto
export pub fnc twice, add as plus from './math.atto';
export pub class Point from './point.atto';
```

Not supported yet: namespaces that span several files, `import pkg '...' as x`,
renaming a re-exported class, and re-exporting other declaration kinds.
Aliases may not be names this compiler reserves, such as `http` or `net`.

## Toolchain

```toml
[toolchain]
attoc = "^0.2"
atto = ">=0.2, <0.4"
```

The versions of `attoc` and `atto` that the project works with. The rules are
`language/toolchain-requirements-v1.md` in atto-spec. This compiler refuses a
table that is not valid, in every manifest that it reads. It does not compare the
versions with its own, because `attoc` is another compiler.

## Library profile

Oreslang has exactly two public library layers:

- `ores.core`: freestanding/no-OS source.
- `ores.std`: hosted/platform source.

The optional build selection is:

```toml
[build]
library_profile = "std"
```

The only accepted values are `core` and `std`. Omitting the setting defaults
to `std` so existing hosted projects keep their behavior. Unknown build keys
and old multi-tier values such as `hosted`, `freestanding-core`, `alloc`,
`actor`, and `otp` fail closed.

Canonical compiler-owned imports are `ores.core/*` and `ores.std/*`.
Existing `std/*` imports remain a compatibility spelling for `ores.std/*`
during migration; they do not create another library layer.

`ores.core` is downward closed: a compiler-owned core module may import only
another `ores.core` module. It cannot reach `ores.std`, Java host classes,
project files, or `ORESLANG_PATH`. `ores.std` may depend on `ores.core`
or `ores.std`, but not on application/ambient source from inside the trusted
compiler-owned registry.

The Java/Graal backend is hosted and currently executes only the `std`
profile. A requested `core` build is rejected before import traversal,
parsing, compiler emission, or guest execution. Java may still execute
`ores.core` source as part of a hosted `std` build for semantic
conformance; that is not a bare-metal/no-OS execution proof.

Allocation, actors, supervision, and clocks are not separate public library
tiers. Freestanding implementations belong beneath `ores.core`; adapters
that require OS/host services belong beneath `ores.std`.

