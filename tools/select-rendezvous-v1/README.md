# JVM rendezvous guest experiment

This tool lowers the checked select IR into Java 21 source. Node runs the
frontend and emitter only. Java executes the guest, including channel storage,
pending tickets, matching, commit, cancellation and checked arithmetic.

Use atto-source.js at 6b7e4d81d571328e212a1c20dde5f7b7536e1adb and
atto-platform-conformance at 8a71e653707cbc0fdf045d21010791c5e6d85c28.
Run from the Java repository root with JDK 21 and Node 24.

```sh
export ATTO_JS=/path/to/atto-source.js
plans=/path/to/atto-platform-conformance/fixtures/select-plans
node tools/select-rendezvous-v1/test.mjs "$ATTO_JS" "$plans" --edits
python3 "$plans/rendezvous-v1/check.py" --adapter tools/select-rendezvous-v1/run.sh
```

The --edits mode adds ten generation and turn tests to the original 51
cases. Omit the option for the older conformance checkout. The batch test
compiles all guest bodies together, using a fresh lane per
program. The adapter runs one fresh JVM per guest. The 16 negative cases test
the shared frontend. They do not establish independent Java parser coverage.

## Boundaries

This is a straight-line, single-owner execution profile. A live ticket sees
published changes. A snapshot retains the arm table at registration. An edit
batch publishes once. Group matching stages assignments before consuming any
input and excludes self-matches. Every successful pump iteration retires at
least one wait. Pending work with no producer at join fails deterministically.

An arm handle names one installation. Removing a stale or foreign handle
does nothing. Disabling and enabling the arm preserves that identity.
Reinstalling the same key and channel creates a new identity.

Waits on the same generation share the next logical turn. Only commitment
advances it, including a selected sender in an unbuffered transfer. Edits
copy the turn at publication. A later win on the old snapshot cannot move
the new generation's turn.

Only immediate deadlines are supported. The lane is isolated from production
ChannelRuntime and actor scheduling. No multi-actor fairness, GraalVM
Native Image, Truffle or production CLI parity is claimed.

## Source contracts and layers

The merged typed-v1 corpus at atto-platform-conformance
f8501202bcfceed94b35e0586b3ebc69dd5bc239 has 9 guest programs and 13
frontend diagnostics. With that checkout, use the following command.

```sh
node tools/select-rendezvous-v1/test.mjs "$ATTO_JS" "$plans" --main
```

The default test command requires the larger draft corpus above. Its
additional buffered send cases follow atto-spec PR 1152. Unbuffered
rendezvous remains experimental. The readiness spellings `upon`, `when`,
`case` and `ready` are equivalent. See atto-spec
language/select-arm-policies-v1.md at 6b4dae81f8e736251bcd98c85d5127ed1c8413db.
A receipt records the winning generation, zero-based logical index and key.
A private edit draft publishes once if any operation changed it, including
when later operations undo the change. Projection runs once after commit.
Decode or projection failures are delivered on join without replay.

The layer contract is atto-common-source docs/FREESTANDING_LIBRARY_LAYERS.md,
docs/SHARED_STDLIB.md and contracts/library-layers-v1.json at
8e4dd53bf2a183f82c4a6a5984536e5ad44b0503. The manifest assigns std.future to
std with allocator and host.scheduler capabilities. It lists no portable
SelectPlan unit. This backend adapter uses the JVM heap and a hosted lane.
It cannot be linked as allocation-free core or allocator-supplied alloc.
There is no new shared library unit or vendor lock change.

The embedding API requires an explicit resolved target with layer std and
hostedJvm true. The dedicated test launcher run.sh selects hosted std by
default. Set ATTO_SELECT_LAYER=core or alloc to test rejection before
emission. Direct invocation requires `emit.mjs JS_ROOT FILE std --hosted-jvm`.
These are test adapter options only. Integration with the compiler's
production capability registry and final-image verification remains open.
