# Java receiver and namespace checks

Use the [lookup guide](IMPLICIT_SELF_CALL_LOOKUP_V1.md) and the [language contract](https://github.com/atto-lang/atto-spec/blob/main/language/implicit-receiver-qualified-calls-v1.md).

Within an instance method, direct calls select lexical bindings before the receiver family. An arity error cannot fall through to a matching file function. The linked fixture exercises four calls in this order.

| Call | Expected value | Selection |
| --- | --- | --- |
| `roodles()` | 7 | Lexical receiver |
| `self.roodles()` | 7 | Explicit receiver |
| `pkg::roodles()` | 99 | Current file |
| `imports::roodles()` | 23 | Explicit named function import |

The import runs in the caller after the instance call returns. The current ownership checker rejects an opaque import while the implicit self loan is live. A separate linked negative test preserves that restriction.

The compiler currently rejects extraction of `pkg::roodles` and `imports::roodles` as unchecked function values. A successful direct call grants no permission to capture a receiver or export a callable. Actor visibility, ownership and suspension checks still apply.

Run `bash ci/run_class_qualifier_proof.sh` in a clean checkout with the independently recorded `EXPECTED_SOURCE_COMMIT` and `EXPECTED_SOURCE_TREE_SHA`. The hosted JVM profile requires 18 receiver and 18 import tests plus the linked program. A hosted result only covers that profile.
