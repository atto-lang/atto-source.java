# Native scalar recovery frame v1

A restricted C11 lowering of the checked source recovery plan. Only closed
synchronous literal scalar factories and normal return or an explicitly resolved
raise are admitted. The selected recovery result is loaded from the verified
automatic capture cell; normal returns bypass recovery. All cells are retired
with volatile writes before returning. The compile-time cursor path is checked
against the plan, but no dynamic recovery callback ABI or ErrorView is emitted.
The sole output ABI is a valid writable int64_t pointer, with null rejected.

The hosted tests compile actual emitted source on GCC/Clang O0/O2 and exercise
16 closed source paths per build, with ASan/UBSan, null controls, strict
undefined-symbol inspection and static stack reports. These are not proof of
physical placement for every compiler/ABI, general recovery routing, arbitrary
observable Error creation or allocation failures, cancellation, or JVM frame
integration. An admitted literal built-in Error is eliminated only in this
experimental closed scalar result profile; the handler cannot observe it.
Source-level delegation remains subject to parser/type admission and is not
claimed covered by these native fixtures.
