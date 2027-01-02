# Sequence write recovery corpus v1

Six exact checked-profile Java guest programs and expected stdout traces, extracted
without source rewrites from qualified Java #2572 at 60a7944ce58e7c44f5fd2cbe880323c3c7d10ff5.
The corpus has five rejected dynamic indices and one admitted write. All programs
observe catch/finally routing, three slots, and a subsequent valid write.

Manifest SHA-256: 63f6a42cdf17f9d760dc0dd5698be4f819b8e36e5f7266a7b0d77478da1434ab. Each row pins source and expected stdout bytes.
Java admission uses parseAndTypeCheckNumericProfile(source, true), then executes
the unchanged source as .atto. The JS program-v2 and atto-scalar-v1 probes consume
these identical bytes with their own profile admission; no header or syntax rewrite.

On JS be6ff2738b5b5610c4de02ab98c42f2ffba3cde8 both profiles reject all six at
void-function admission. This is UNSUPPORTED, not a runtime result or parity pass.
Later parser/array/catch/finally support is not established by that first diagnostic.
Do not translate these sources to host JS and call that compiler parity.

The corpus is a bounded conformance target, not a general ownership, concurrent
write, native AOT, or unbounded implementation proof.

**Bad indexes now panic in Java.** The five stdout files with a bad index say `caught`.
atto-spec chapter 17 makes a bad `a[i]` a panic, which no `catch` handles, so the Java test
expects `finally` and a failing program for them, as the Rust compiler's probe does. It uses
the expected stdout only for the valid index. The corpus files are unchanged.
