# Building portable select guests as direct JVM jars

The Java compiler accepts a jar destination for the experimental
`--select-arms-v1` profile. Use a full JDK for compilation. The output
contains just a manifest and AttoGuest.class. The guest runs with java.base
and uses the build JDK's class-file target. Use the same JDK for both steps
or a compatible newer runtime.

## Standalone build

From the repository root, with JDK 22 or later, compile these four sources
once. No Maven or Truffle classpath is needed for this path.

```sh
base=src/main/java/dev/oreslang
javac -proc:none -d target/select-builder \
    "$base"/compiler/SelectArmsV1.java \
    "$base"/compiler/SelectArmsGuestV1.java \
    "$base"/runtime/BoundedSourceReader.java \
    "$base"/launcher/SelectArmsJarV1.java
java -cp target/select-builder dev.oreslang.launcher.SelectArmsJarV1 \
    --select-arms-v1 example.atto -o example.jar
java --limit-modules java.base -jar example.jar
```

An example program that prints 42 follows.

```atto
pub susp fnc main(): int {
  val Channel<int> jobs = Channel.new<int>(1);
  writech jobs,42;
  const int n = await select<int> { upon jobs >> val x -> x; };
  return n;
}
```

The existing OresMain launcher also accepts
`--select-arms-v1 example.atto -o example.jar`. Its legacy `run` path still
uses Truffle. A jar build never falls back to that evaluator. Output must
be a new file. Source rejection or compilation failure produces no jar.

## Reproduce the checks

```sh
javac -proc:none -cp target/select-builder -d target/select-builder \
    tests/select_arms_v1/DirectJarCheck.java
java -cp target/select-builder dev.oreslang.launcher.DirectJarCheck \
    tests/select_arms_v1/corpus.txt 167
```

Pass the expected case count for the pinned corpus. The check launches each
accepted jar in a fresh JVM limited to java.base, checks exact integer output
or arithmetic overflow, and compares each compiler rejection with its full
diagnostic. It also checks jar entries, repeatable bytes and refusal to
replace an existing file.

The portable pass determines winners before execution for a bounded program
with known local producers. These jars exercise direct code generation and
checked runtime arithmetic. They do not exercise dynamic SelectPlan, actor
suspension, Truffle optimization or Native Image.
