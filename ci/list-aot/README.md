# Bounded list guest compiler

For a bounded .atto guest on Linux, a .jar output selects direct JVM
compilation. Other outputs select Native Image. Use --list-llvm to
request the independent LLVM compiler explicitly.
The .ores device build and general execution route are unchanged. This is
an extension-based route. It does not enable the general Atto compiler
to lower comprehensions in arbitrary programs.

```sh
# A full JDK suffices for the JVM route. --list-jar also works explicitly.
oreslang build input.atto ./guest.jar
java -jar ./guest.jar

# Use a GraalVM JDK with native-image installed.
export GRAALVM_HOME=/absolute/path/to/graalvm
oreslang build --list-native input.atto ./guest-native

# Use the independent C++ frontend from atto-source.llvm PR 2574.
export ATTO_LIST_LLVM_DRIVER=/absolute/path/to/tools/list-aot/build_list_aot.py
export ATTO_LIST_FRONTEND=/absolute/path/to/list_frontend
oreslang build --list-llvm input.atto ./guest-llvm
```

Use trusted absolute tool paths. The LLVM route requires /usr/bin/python3,
LLVM 19 and cc. All routes accept regular non-symlink inputs up to
128 KiB. They snapshot the input in a private temporary directory beside
the requested output, require a new output path and publish by hard link.
Missing tools and rejected guests fail without switching backends.

The Java profile uses the strict parser. The compiler emits straight-line
Java and LLVM IR with ordinary loops and conditionals. It does not embed
Atto source, a parser, or a guest interpreter in the generated program.
There is no implicit change to NativeBuildMode or release qualification.

Run `bash ci/list-aot/test.sh` from the repository with a GraalVM 25 JDK,
Native Image and clang installed. A JVM run alone is insufficient. The
test builds separate executables for each fixture and checks a deliberately
reversed result as a control. LC01–07 and LC11–14 are copies from
atto-lang/atto-platform-conformance@7aa8ef12ba301dc0cea49e6b370b1ff385ac61f6.

With compiled parser classes in CLASSES, compile one guest into a fresh directory.

```sh
java -cp "$CLASSES" dev.oreslang.parser.ListAot input.atto out
clang -O2 -x ir out/guest.ll -o out/llvm
javac -d out out/Guest.java
native-image --no-fallback -cp out -o out/native Guest
```

The profile requires a single public int main and a literal exit or conditional
choice of exit codes. Locals use val with int, List<int> or List<bool>.
A comprehension initializer may omit the destination type. The projection
determines the element type even when every guard fails. This does not
infer aliases or arbitrary local initializers.
Sources are homogeneous integer or Boolean lists or dependent list literals. Integer operands must
stay in a conservatively proven signed 32-bit interval. No effectful calls,
borrowed elements, arbitrary iterators, captures, escaping lists, or actor
execution are accepted. Bound the profile to 32 qualifiers per comprehension,
128 statements, 8192 aggregate element slots and 65536 generator visits.
The element-slot bound counts static sites. The Java target may allocate
temporary arrays repeatedly. A bare empty generator literal lacks an element type. Use a typed local such as `val List<bool> flags = [];` first. These limits are compiler profile restrictions,
not language guarantees. The LLVM target assumes a 64-bit host with libc.

The list profile retains an Ast.ComprehensionExpr with head location and
ordered clause operands. Qualified calls can supply a dependent generator
source. The bound on visits includes activations of inner comprehensions.
Ordinary parser modes still refuse to hand these nodes to unprepared visitors.

Run `z3 ci/list-aot/bounds.smt2` and expect eight unsat results followed by
one sat control. These are
local mathematical obligations for initialized prefixes, filtered append,
nested cardinality, integer bounds, ordered output and reverse prefix cleanup. They do not prove that emitted
instructions refine the model, or establish general ownership safety.

Boolean projections store canonical 0 or 1 in the existing 64-bit element
slots. Loads recover a Boolean before evaluating guards. A declared
List<bool> gives an empty literal its element type. Mixed elements,
implicit integer truthiness, and arithmetic on Booleans are rejected.

Run `bash ci/list-aot/test-cli-llvm.sh "$CLASSPATH"` with the complete
launcher classpath and the LLVM tool variables above to test the real
OresMain routing. The Native Image workflow checks implicit JAR
and native output selection through OresMain for the products example.
Other fixtures exercise the same ListBuildCommand handler directly.

## Generator ownership in the bounded profile

```atto
val flags = list! for x in borrow! xs, -> x > 1;
val result = list! for x in take! xs, for b in borrow! flags, when b, -> x * 2;
```

A shared generator reads a named list without consuming it. A consuming
generator transfers the named list's storage once, before testing its
length. It must be the first generator of a direct local comprehension
initializer. Nested and subsequent generators cannot move a list, even
under a false guard. Later reads of the moved binding fail, including
after a binder of the same name leaves scope. Direct borrow projections
are rejected. Element values remain scalar integers and Booleans.

These rules rely on the absence of alias creation, mutation, arbitrary
calls and suspension in this profile. They do not implement a general
borrow checker or cleanup for destructible elements. The ownership
fixture corresponds to LC28. LC15 changes only the final read.

## Compiler checks before output

ListPlan builds typed slots and nested generator, guard and append operations.
It checks interval and work bounds, then runs the standard type and ownership
passes. If the checker rewrites the program, it rebuilds the plan and
rechecks the bounds on that tree. Both Java and LLVM emitters consume
the checked plan. Run `bash ci/list-aot/test-jar.sh "$CLASSPATH"` with the
compiled main and test classes to exercise standalone JARs without GraalVM. The independent C++ driver
continues to enforce its own admission checks.

Each generator source resolves in the preceding lexical scope. Its binder
and any shared source loan remain in scope for the later qualifiers and
projection. The checker snapshots move state after evaluating the source
and rejects moves of outer owners across repeated iterations. Direct
visitor tests exercise type errors, loan escape and reads after a move
without going through the bounded emitter.

The normal parser still restricts these expressions to the list profile.
The general backend visitors, arbitrary iterators and destructible
element cleanup remain outside this change.

## Strict single-unit build

`OresCompiler.compileForBuildStrictAtto` also lowers a direct local
`list!` initializer in an ordinary synchronous function. For example,

```atto
pub fnc squares(List<int> numbers): List<int> {
    val result = list! for x in numbers, when x > 3, -> x * x;
    return result;
}
```

The original clauses pass strict type and ownership checking. The compiler
uses the checked projection type for the new list, generates ordinary
read-only loops and guards, appends surviving values, then transfers the
completed list into the declared binding. Nested qualified generators
allocate inside the enclosing guards. The compiler checks this new program
again before tree shaking. The short form remains a direct initializer.
The standalone parser and unaudited consumers keep their existing restrictions.

This path handles scalar integer and Boolean lists in direct function-body
bindings. It rejects imports, unsupported placements and unclear numeric
widths. For equality on an integer element, a fresh, unobserved local
`List<int>` initialized with integer literals supplies an exact width for
a first read-only traversal. A runtime list parameter alone does not
establish this evidence.

Run `dev.oreslang.compiler.StrictListBuildEntryTest ci/list-aot` on the
Maven test classpath. It checks 19 conformance programs and compares the
generated loop to a hand-written loop. These are compiler checks through
tree shaking. Executable tests below the separate bounded entry point
cannot qualify runtime-input functions.
