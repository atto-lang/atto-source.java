# JVM rendezvous guest experiment

This tool lowers the checked select IR into Java 21 source. Node runs the
frontend and emitter only. Java executes the guest, including channel storage,
pending tickets, matching, commit, cancellation and checked arithmetic.

Use atto-source.js at 21d1f9955d02991883846d3e0d61069ca4911544 and
atto-platform-conformance at 177a248b54b8c481e58d342e4dbb81e15f0d0cb7.
Run from the Java repository root with JDK 21 and Node 24.

```sh
export ATTO_JS=/path/to/atto-source.js
plans=/path/to/atto-platform-conformance/fixtures/select-plans
node tools/select-rendezvous-v1/test.mjs "$ATTO_JS" "$plans"
python3 "$plans/rendezvous-v1/check.py" --adapter tools/select-rendezvous-v1/run.sh
```

The batch test compiles all guest bodies together, using a fresh lane per
program. The adapter runs one fresh JVM per guest. The 16 negative cases test
the shared frontend. They do not establish independent Java parser coverage.

## Boundaries

This is a straight-line, single-owner execution profile. A live ticket sees
published changes. A snapshot retains the arm table at registration. An edit
batch publishes once. Group matching stages assignments before consuming any
input and excludes self-matches. Every successful pump iteration retires at
least one wait. Pending work with no producer at join fails deterministically.

Only immediate deadlines are supported. Positive delays and arm handles
are outside this profile. The lane is isolated from
production ChannelRuntime and actor scheduling. No multi-actor suspension,
fairness, GraalVM Native Image or production CLI parity is claimed.

## Source contracts and layers

The merged typed-v1 corpus at atto-platform-conformance
f8501202bcfceed94b35e0586b3ebc69dd5bc239 has 9 guest programs and 13
frontend diagnostics. With that checkout, use the following command.

```sh
node tools/select-rendezvous-v1/test.mjs "$ATTO_JS" "$plans" --main
```

The default test command requires the larger draft corpus above. Its
additional buffered send cases follow atto-spec PR 1152. Unbuffered
rendezvous and `upon` as ordinary readiness are experimental extensions.
No separate trigger semantics are inferred for `upon`. See atto-spec
language/select-arm-policies-v1.md at a37ca67490aa21c9ea5ccad0811dcfed49fb30c8.
A receipt records the winning generation, zero-based logical index and key.
A private edit draft publishes once if any operation changed it, including
when later operations undo the change. Projection runs once after commit.
Decode or projection failures are delivered on join without replay.

The layer contract is atto-common-source docs/FREESTANDING_LIBRARY_LAYERS.md,
docs/SHARED_STDLIB.md and contracts/library-layers-v1.json at
62e56dff9f4d93e5fc30b145763f19939f8624b7. The manifest lists no portable
SelectPlan unit. This backend adapter uses the JVM heap and a hosted lane.
It cannot be linked as allocation-free core or allocator-supplied alloc.
There is no new shared library unit or vendor lock change.

The embedding API requires an explicit resolved target with layer std and
hostedJvm true. The dedicated test launcher run.sh selects hosted std by
default. Set ATTO_SELECT_LAYER=core or alloc to test rejection before
emission. Direct invocation requires `emit.mjs JS_ROOT FILE std --hosted-jvm`.
These are test adapter options only. Integration with the compiler's
production capability registry and final-image verification remains open.
