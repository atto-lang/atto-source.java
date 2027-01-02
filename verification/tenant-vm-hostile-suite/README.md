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

## Files

A tenant reaches only the files that its host grants. `TenantFiles` does that, and `TenantRun` has `--files` and the
permissions. This copies `in/a.txt` with the guest `copier.atto` from `tests/tenant-vm/lowered/typed`:

```sh
TenantRun --core core/libtenantvm.so --kind 1 --files 0 --allow-read=in --allow-write=out copier.atto \
  'init:[{"ActorRef": 0}]' '{"source":"in/a.txt","to":"out/a.txt"}' -- --typed-compiler atto-nominal-wasm --scratch-bytes 131072
```

`FilesSuite.java` checks it with the same guest. It makes a folder in the current one, and removes it if all is well:

```sh
java --enable-native-access=ALL-UNNAMED -cp classes FilesSuite core/libtenantvm.so GUESTS
```

## Web servers

`TenantHttp` is the same for web servers, and `TenantRun` has `--http` and `--allow-net`. This gets a page and posts it
elsewhere, with the guest `relay.atto`:

```sh
TenantRun --core core/libtenantvm.so --kind 1 --http 0 --allow-net=example.com,localhost relay.atto \
  'init:[{"ActorRef": 0}]' '{"source":"https://example.com/","to":"http://localhost:8000/"}' \
  -- --typed-compiler atto-nominal-wasm --scratch-bytes 131072
```

`HttpSuite.java` checks it with the same guest, and with servers of its own on 127.0.0.1:

```sh
java --enable-native-access=ALL-UNNAMED -cp classes HttpSuite core/libtenantvm.so GUESTS
```

## New code for a tenant that runs

`TenantVm.upgrade` gives the actors of a running tenant the code of another guest. They keep their references, their waiting
messages and their state. Both guests have to be built with an `atto-nominal-wasm` that names the state of each actor, and
the core refuses a guest whose messages or state have another form.

`UpgradeSuite.java` checks it with versions of `shop.atto` that the core's own tests build:

```sh
java --enable-native-access=ALL-UNNAMED -cp classes UpgradeSuite core/libtenantvm.so GUESTS
```

## `atto deploy` for tenants

`TenantDeploy` lets an operator do the same from outside, with the `atto-deploy` command: some tenants first, all of them
later, and back if the new code fails. Offer each program once, open its tenants through the `TenantDeploy`, and keep a
thread in `TenantDeploy.poll`. `docs/ATTO_DEPLOY_CONTROL_V1.md` in `atto-source.llvm` describes the commands.

`DeploySuite.java` checks it with the same guests as `UpgradeSuite.java`, and is the operator itself:

```sh
java --enable-native-access=ALL-UNNAMED -cp classes DeploySuite core/libtenantvm.so GUESTS
```

Needs JDK 22 or later. Passing does not admit untrusted tenants to this backend. That also needs the Spectre
tests and an outside security review.

## What runs beside a guest

Two hardware threads of one core share its caches, so what runs on one can measure the other. On Linux 5.14 and later the system
can keep the second one idle while a guest runs. The argument `coreScheduling` of `TenantVmHost` asks for that, and `besideGuests` says what it got. It costs throughput, so it is off by default. In a virtual machine the
hypervisor has to do the same, or other machines can still run there.

A processor also remembers where branches went, and that can steer what it runs ahead of time for the next tenant. The last argument of `TenantVmHost`
asks it to forget that between two tenants, and `predictors` says what the host got. This needs Linux with a small
[kernel module](https://github.com/atto-lang/atto-source.llvm/blob/main/tools/tenant-vm/kernel/README.md), and a free core for each
carrier. It is one layer of several, and untrusted guests stay refused.

## AttoAssembly, experimental

`AttoSuite` also runs `tests/tenant-vm/assembly/cases.tsv`, with a guest that `atto-lower-assembly` of `atto-source.llvm` made from
AttoAssembly programs. That tool writes the same folder as `atto-lower-guest`, so this library needs nothing else to load it.
AttoAssembly is not an approved format for untrusted code. Load such guests only as reviewed ones:

```sh
java --enable-native-access=ALL-UNNAMED -cp classes AttoSuite core/libtenantvm.so GUESTS ASSEMBLY_CASES_TSV
```
