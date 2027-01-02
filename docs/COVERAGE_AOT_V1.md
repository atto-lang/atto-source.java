# Coverage in directly compiled programs

`StaticNominalAotCli` can compile one counter per coverage site into the class file. The program counts its own functions, statements and branches while it runs; no evaluator, JIT or class generation is involved.

```sh
CLI="java -cp $CP dev.oreslang.compiler.StaticNominalAotCli"
NAME=$($CLI --coverage-map=map.json --coverage-unit=src/main.atto src/main.atto classes)
java -cp classes:$CP "$NAME" map.json run.json my-test
atto-coverage import-map "$DB" map.json
atto-coverage import-run "$DB" run.json
```

`--coverage-unit` is the logical source path used in the site keys. The class directory, the map and the run file must not exist yet. The program keeps its exit status. If it fails, the run is still written, with `"passed":false`.

## What is counted

The sites and keys are those of the evaluator's `--coverage-map` and of `atto-source.rs --coverage=full`: function entry, each statement, each branch arm and a missing `else`. A self tail call counts as a function entry. A function that `main` never reaches is not compiled, and its sites stay in the map with count 0. Java syntax trees carry no positions, so every line and column is 0 (unknown).

The evaluator and compiled programs are separate profiles. Their maps have different `target`, configuration and artifact digests, so their runs are never merged.

## Limits

- One source file made only of plain functions. Classes, imports, lists, lambdas, `throw`, `catch` and `defer` are refused with `E_COVERAGE_UNSUPPORTED`, before anything is written.
- The program must also be one that the direct compiler accepts.
- Compiled HTTP servers and actors have no counters.

## Checks in every build

- Each site of each compiled function has exactly one probe.
- Removing the probes gives exactly the ordinary generated code.

A violation is a compiler defect and fails with `E_COVERAGE_INVENTORY`. When the program starts, it refuses a map from another build with `E_COVERAGE_MAP`. That check covers the source, unit, compiler, configuration and sites. It does not cover the class-file digest, which a class cannot contain for itself.
