# Reactive guest probes

Run from the repository root using GraalVM 25.3.4.1.

```sh
mvn -B -ntp -Dmaven.test.skip=true compile dependency:build-classpath -Dmdep.outputFile=target/shared-stdlib-classpath
bash scripts/reactive-guests.sh
```

The offline compiler emits classes once. Both JVM launches use only these classes and the runtime package, with JVM optimization disabled first. Native Image builds from that same classpath with fallback disabled. A rejected source must leave no published classes.

- `scalar-control.atto` must exit 42. It stages both arms in guest code. The second arm overflows after the first succeeds. The guest checks state preservation, retry, and exactly two samples (50, 100). This control exercises ordinary checked arithmetic and mutation only.
- [`reactive-diamond.atto`](https://github.com/atto-lang/atto-spec/blob/14e843226e246a2da9d98eb53366bc337c7bdd25/conformance/reactive-diamond.atto) is the unchanged specification fixture. It probes real Signal, Computed, Effect, nested batch and disposal. The expected result is 42. Batch does not imply rollback. Rejection is reported separately and cannot count as signal support. A passing control alone establishes no reactive semantics.
