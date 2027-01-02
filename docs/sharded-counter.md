# Java compilation of shared sharded counters

The [shared Atto contract](https://github.com/atto-lang/atto-common-source/blob/117434497c7410db6d7dd420029e76ea0de691b3/docs/SHARDED_COUNTER.md)
owns width validation, wrapping arithmetic and reduction. The compiler resolves
both modules from the pinned library. Every run of the compiled guest uses
only the JDK, the generated methods and the atomic cell storage.

From the repository root with JDK 25, build a standalone JAR and run
it with only the base Java module available.

```sh
mvn -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
CP="target/classes:$(cat target/classpath.txt)"
SOURCE=tests/atto_libraries/std_sharded_counter_growth.atto
java -cp "$CP" dev.oreslang.launcher.OresMain build --counter-jar "$SOURCE" growth.jar
java -Xint --limit-modules java.base -jar growth.jar
```

For a native build, set `GRAALVM_HOME` to the absolute path of the
GraalVM JDK containing `bin/native-image`. The launcher passes
`--no-fallback` to Native Image and publishes the executable only after
the tool succeeds. The intermediate JAR is temporary.

```sh
java -cp "$CP" dev.oreslang.launcher.OresMain build --counter-native "$SOURCE" growth
./growth
```

Both programs print `7|7|18|8`. Use a regular, non-symlink input and a
fresh output path. The lower-level `dev.oreslang.compiler.CounterAotCli`
entry point remains available for direct JAR compilation.

The compiler accepts a closed graph with a public, parameterless
void main importing the standard counter module, its core dependency, and
the operations exercised by the [guest corpus](../tests/atto_libraries).
The profiles are experimental. Unsupported constructs fail at build time.
Use typed `u64` literals for unsigned deltas. Each CPU task requires one
unconditional top-level `await`.

The worker pool uses up to the JVM processor count capped at 4096. Each
worker has a stable slot. The main thread shares slot zero. Explicit resize
changes the modulus and keeps old cells alive. An in-progress reduction may
see updates from different instants. Await every task before using the final
sum. The storage also supports the existing hosted adapter until the backend
split is complete. Truffle execution is tested in
[atto-source.graal](https://github.com/atto-lang/atto-source.graal).
