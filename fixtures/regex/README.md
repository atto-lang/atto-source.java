# Java regex Pattern guest profile

Use the Java backend's explicit compiler mode to produce a standalone Java class.
The destination must be fresh and its parent directory must exist.

```sh
atto --regex-guest-v1 fixtures/regex/mixed-array.atto -o AttoRegexGuest.java
javac AttoRegexGuest.java
```

The fixture exports `AttoRegexGuest.run(long)`. It consumes the decimal digits of
the signed argument without constructing a String. A zero-argument function with
a literal subject emits `run()`. Both methods return a long. This mode accepts a
closed subset of Atto and does not change ordinary Truffle match execution.

* Define constant Regex values with quoted patterns. Use `regex! name` to form
  a full-string Pattern. A quoted Atto string needs two backslashes for one
  regex escape. Dot excludes CR and LF. Digit shorthand matches ASCII digits.
  No flags, assertions, captures as values, backreferences or class escapes.
* Pattern constants, constant array indexes and private Pattern functions
  returning a parameter are resolved before code generation. Mixed arrays
  can also contain integer and type patterns. Only regex descriptors can
  reach the string match arms.
* Ordinary matches reject overlap. Ordered matches use `match<int> first`.
  Both check coverage over all scalar strings and reject unreachable arms,
  including an unnecessary wildcard. Results are nonnegative signed 64-bit
  integer literals.
* Input is strict UTF-8 up to 64 KiB. Pattern and subject literals are limited
  to 256 decoded UTF-8 bytes each. There are at most 16 regex arms, 512 NFA
  nodes, 512 DFA states and 16,384 transitions. Exceeding the compiler's
  work budget fails compilation.

Run `node tests/regex-guest.mjs` with JDK 25 on PATH. Add `--native` with
GraalVM Native Image installed to run the same oracle checks on a native
executable. Tests compile the production command and its dependencies directly,
then put each emitted class in a distinct test package for one combined build.
They do not build the full launcher or native-compile the compiler itself.
