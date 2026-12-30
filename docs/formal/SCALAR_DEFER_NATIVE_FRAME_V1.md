# Restricted native scalar defer frame v1

Source passes the existing checked scalar defer CFG admission, then the native
emitter validates owner order, exact cell extent and reverse cleanup order.
Its C11 guest function has a fixed aligned automatic scalar capture array.
The trusted host callback receives values, never a pointer into the array.
No guest capture heap allocation, closure object or allocator call is emitted.
The callback ABI models **ordinary status failures only**, not panic/raise,
cancellation, host unwinding, or permission admission. First nonzero status in
LIFO order wins; every older cleanup runs; output is untouched on failure.
Null host output or callback is rejected before registration. Caller must
provide a valid writable output pointer and a returning trusted callback.

Tests compile real emitted C on GCC and Clang at O0/O2 with ASan/UBSan and
exercise every ordinary status mask for 1..8 captures, including success,
plus null ABI controls. The separate unsanitized object is inspected for
undefined imports (only stack-canary failure is permitted) and static bounded stack-use reports. A stack-use report
is platform/compiler-specific, not a full proof of machine stack placement;
it excludes the host callback stack, stdio implementation, Java compilation
and general runtime allocation. Existing JVM evaluator remains unchanged.
No general MIR, recover or cross-backend conformance claim.
