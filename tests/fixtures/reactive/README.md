# Reactive guest probes

Run from the repository root using GraalVM 25.3.4.1.

```sh
mvn -B -ntp -Dmaven.test.skip=true compile dependency:build-classpath -Dmdep.outputFile=target/shared-stdlib-classpath
bash scripts/reactive-guests.sh
```

The offline compiler emits classes once. Both JVM launches use only these classes and the runtime package, with JVM optimization disabled first. Native Image builds from that same classpath with fallback disabled. A rejected source must leave no published classes.

- `scalar-control.atto` must exit 42. It stages both arms in guest code. The second arm overflows after the first succeeds. The guest checks state preservation, retry, and exactly two samples (50, 100). This control exercises ordinary checked arithmetic and mutation only.
- [`reactive-diamond.atto`](https://github.com/atto-lang/atto-spec/blob/14e843226e246a2da9d98eb53366bc337c7bdd25/conformance/reactive-diamond.atto) is the unchanged specification fixture. It probes real Signal, Computed, Effect, nested batch and disposal. The expected result is 42. Batch does not imply rollback. Rejection is reported separately and cannot count as signal support. A passing control alone establishes no reactive semantics.

## Direct Signal execution

The regular Java frontend above and the [bounded offline Signal compiler](../../../tools/reactive-jvm/README.md)
are independent. The latter reads the same Signal guest with the pinned LLVM
frontend and emits a standalone class. It does not use the evaluator. From
the repository root with the linked instructions' pinned sibling checkouts, run

```sh
bash tools/reactive-jvm/build.sh ../atto-source.llvm ./attoc-jvm
python3 tools/reactive-jvm/check.py ./attoc-jvm ../atto-spec
mkdir -p target/diamond
./attoc-jvm < tests/fixtures/reactive/reactive-diamond.atto > target/diamond/ReactiveGuest.class
java -Xint -Xverify:all -cp target/diamond ReactiveGuest
java -Xverify:all -cp target/diamond ReactiveGuest
native-image --no-fallback -Ob -cp target/diamond ReactiveGuest target/diamond-native
./target/diamond-native
```

All three launches must print 42 with exit status zero. The offline compiler
workflow compares exact output bytes. Its results do not qualify the general
Java frontend or Truffle.
