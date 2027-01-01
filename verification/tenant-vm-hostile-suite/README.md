# Hostile tenant suite, from Java

Runs the shared attack table from `atto-source.llvm` (`tests/tenant-vm/hostile-suite`) against the shared
tenant-VM core, through this repository's host library (`dev.atto.tenancy`), and then checks what that library
promises. The rules of the attacks are in that folder's README. While it runs, other threads force garbage
collections and take implicit null checks, because the JVM and the core both handle SIGSEGV.

```sh
cmake -S LLVM/tools/tenant-vm -B core && cmake --build core            # libtenantvm
# LLVM/tests/tenant-vm lowers the guest, to lowered/hostile_bounds
javac -d classes ../../src/main/java/dev/atto/tenancy/*.java HostileSuite.java
java -XX:TieredStopAtLevel=1 --enable-native-access=ALL-UNNAMED -cp classes HostileSuite core/libtenantvm.so GUEST SHA256 CASES_TSV
```

`-XX:TieredStopAtLevel=1` matters. The optimizing compiler soon replaces a null check that keeps failing with a
plain branch, and then the run no longer shows that the two signal handlers get along. Run it without the flag as
well.

For a Graal native image, `reachability-metadata.json` lists the native calls:

```sh
native-image -cp classes -H:ConfigurationFileDirectories=$PWD --enable-native-access=ALL-UNNAMED HostileSuite
```

`AttoSuite.java` runs the compiled `.atto` actors of `tests/tenant-vm/atto-suite` in the same way, and has to get the answers in
its `cases.tsv`. GUESTS is the folder that holds `atto_counter` and the others:

```sh
javac -d classes ../../src/main/java/dev/atto/tenancy/*.java AttoSuite.java
java --enable-native-access=ALL-UNNAMED -cp classes AttoSuite core/libtenantvm.so GUESTS ATTO_CASES_TSV
```

## One command

`dev.atto.tenancy.TenantRun` compiles an `.atto` file, starts one of its actors in a tenant VM inside its own process, sends
it the messages and prints the answers. It needs `atto-lower-guest` and `oreslang-llvmc` from `atto-source.llvm`, and wabt
and clang, in `PATH`. `check-run-command.sh` in the same folder as the cases tests it:

```sh
java --enable-native-access=ALL-UNNAMED -cp classes dev.atto.tenancy.TenantRun --core core/libtenantvm.so counter.atto 5 7 -2
```

If the actor takes typed messages, they are JSON, and `init:` comes before the actor's arguments. These guests need
`atto-nominal-wasm` from `atto-source.rs`. `AttoSuite` runs their `typed-cases.tsv` too:

```sh
TenantRun --core core/libtenantvm.so shop.atto 'init:[10]' '{"item":"tea","count":2}' -- --typed-compiler atto-nominal-wasm
```

Needs JDK 22 or later. Passing does not admit untrusted tenants to this backend. That also needs the Spectre
tests and an outside security review.
