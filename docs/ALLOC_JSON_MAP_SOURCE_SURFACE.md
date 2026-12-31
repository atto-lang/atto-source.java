# alloc/json integration and source surface

This branch reconciles the older allocator module / scalar-map / stringify stack
with the newer compiler-owned JSON foundation in PR #1118. It retains the base
branch's class-based admission and single guarded runtime encoder rather than
introducing a competing module namespace or duplicate encoder.

Canonical imports (existing base contract):

```ores
import class JsonValue from "alloc/json";
import class Json from "alloc/json";
```

The checked base includes explicit Json.of, Json.array, Json.object, Json.parse,
Json.stringify and Json.decode<T> admission. JsonValue is opaque, not an ambient
host wrapper. Scalar construction is explicit; exact numeric carriers must be
admitted by the compiler. Do not resurrect implicit float lifting or unreviewed
move-only reads. Class decoding still requires a reviewed constructor/factory
contract. The current typed decode path builds a JSON tree before conversion;
direct schema-specialized decoding is separate pending work.

## Semantic overlap disposition

- The earlier unified CoreLibrarySources resolver is replaced by the base's
  distinct AllocLibrarySources and @alloc identities, with its packaged-resource,
  source-budget and no-shadow checks.
- Preserve the base's stricter alloc-to-alloc dependency policy. The older
  proposed alloc-to-std import relaxation is not admitted by this reconciliation;
  it requires independent library-profile agreement.
- Keep the base evaluator, ownership and type checking, including explicit
  factory admission, owned insertion rollback and exact checked target metadata.
  Do not reintroduce the obsolete module Json path or implicit scalar writes.
- Retire the earlier duplicate AllocJsonCodec implementation in favor of the
  base's OresJsonValue.stringify / stringifyObject guarded encoder. Its stricter
  default output quota remains in force. The original commits remain ancestors.
- Existing canonical guest tests cover resolver shadowing, typed map admission,
  factory construction, non-consuming stringify and move-only rollback.
  Port old distinct path rejection, exact integer, escaping and nested JSON
  wire expectations to the canonical test classes.
- Harden both bundled-library path splitters to reject empty final segments,
  including a suffix-removal alias ending in a slash.

This is a semantic branch integration, not a merge to main or a claim of executed
guest coverage. Exact-head full Java/GraalVM tests, overlap review and required
checks remain mandatory.
