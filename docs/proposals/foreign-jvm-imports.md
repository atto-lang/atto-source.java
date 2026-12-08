# Draft: jvm foreign imports

Status: design proposal, not implemented or approved syntax.

```atto
import jvm java.lang.Math as math;
let result = math.sqrt(144.0);
```

## Compiler contract

- Parse import jvm qualified.name [as alias]; preserve source spans and reject unsupported backend imports.
- Resolve only declared build-time dependencies; pin artifacts and record checksums. Inspect classfile/JAR metadata without initializing classes.
- Construct nominal foreign symbols and resolve overloads statically using explicit conversion rules. Preserve exact foreign member identity; normalize names to snake_case and reject collisions.
- Lower to typed foreign-call IR with JVM invocation kind and method descriptor; no reflective fallback. Start with public static primitive methods; constructors, generics and instance methods follow.
- Keep foreign objects opaque and non-Sendable by default; do not claim ownership safety from metadata alone.

## Acceptance gates

Positive: Math.sqrt(144.0) returns 12.0 in JVM and GraalVM Native Image executable. Negative: missing type, missing member, wrong arity, ambiguous overload, alias collision, unsupported backend, undeclared dependency. Verify no foreign initialization during metadata discovery. Compare diagnostic categories with sibling backend. No pass claims until actual execution.

Coordinate grammar and diagnostics with atto-spec, formatter and platform conformance. Audit existing parser and lowering before implementation.
