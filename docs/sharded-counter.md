# Java compilation of shared sharded counters

The [shared Atto contract](https://github.com/atto-lang/atto-common-source/blob/117434497c7410db6d7dd420029e76ea0de691b3/docs/SHARDED_COUNTER.md)
owns width validation, wrapping arithmetic and reduction. The compiler resolves
both modules from the pinned library. Every run of the compiled guest uses
only the JDK, the generated methods and the atomic cell storage.

With a JDK 25 build and the compiler plus its dependencies on `$CP`, use

```sh
java -cp "$CP" dev.oreslang.compiler.CounterAotCli tests/atto_libraries/std_sharded_counter_growth.atto growth.jar
java -jar growth.jar
native-image --no-fallback -jar growth.jar -o growth
./growth
```

Both commands running the program print `7|7|18|8`. The compiler rejects an
existing output path. It accepts a closed graph with a public, parameterless
void main importing the standard counter module, its core dependency, and
the operations exercised by the [guest corpus](../tests/atto_libraries).
The separate entry point is experimental. Unsupported constructs fail at
build time. Use typed `u64` literals for unsigned deltas.

The worker pool uses up to the JVM processor count capped at 4096. Each
worker has a stable slot. The main thread shares slot zero. Explicit resize
changes the modulus and keeps old cells alive. An in-progress reduction may
see updates from different instants. Await every task before using the final
sum. The storage also supports the existing hosted adapter until the backend
split is complete. Truffle execution is tested in
[atto-source.graal](https://github.com/atto-lang/atto-source.graal).
