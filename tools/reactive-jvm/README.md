# Offline JVM signal compiler

This opt-in Rust compiler emits a JVM class directly from the bounded signal
plan shared with the LLVM and browser backends. It does not invoke javac,
Truffle or a guest interpreter. It is separate from the regular Java parser.
Use the frontend from atto-lang/atto-source.llvm at f488c2abba5039b1521096402bf933402cc5ab3d
and the corpus from atto-lang/atto-spec at a9f9da89d137c657d912854020744712778a6ba4.

From the repository root with sibling checkouts, Rust, Git, Python and a JDK:

```sh
bash tools/reactive-jvm/build.sh ../atto-source.llvm ./attoc-jvm
python3 tools/reactive-jvm/check.py ./attoc-jvm ../atto-spec
./attoc-jvm < ../atto-spec/conformance/reactive-main.atto > ReactiveGuest.class
java -Xint -Xverify:all ReactiveGuest
native-image --no-fallback -Ob -cp . ReactiveGuest reactive-guest
./reactive-guest
```

Check the compiler exit status before consuming stdout. Invalid input
exits 2 without class bytes. Input is UTF-8 up to 65,536 bytes. JVM method
and signed branch size limits also apply. Each run uses fresh primitive
locals. Checked overflow raises ArithmeticException before printing.
The static graph has no actor placement, dynamic graph allocation or general
payload loans. This does not certify zero process GC or sealed images.
