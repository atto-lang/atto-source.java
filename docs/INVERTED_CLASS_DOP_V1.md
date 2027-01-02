# Inverted classes and columnar DOP — stage-one contract (2026-10-18)

Status (2027-01-01): **`define inverted class`, `define inverted struct` and `InvertedArray<T>` run on this backend**; the section "What runs today" says exactly what. The rest of this document is the staging contract from 2026-10-18. It describes more than is implemented: handles, `columns`, `to_aos()` and everything under P1 and P2 do not exist here.

## What runs today

```text
define inverted class Particle as
    pub float x;
    float vx;

    constructor(float x, float vx) {
        self.x = x;
        self.vx = vx;
    }

    pub move(float dt): void {
        self.x = self.x + self.vx * dt;
    }
end

const mut ps = new InvertedArray<Particle>();
ps.push(new Particle(1.0, 3.0));
ps[0].move(0.5);
for (const mut p of ps) {
    p.move(0.5);
}
```

- A class is written and used as an ordinary class. In an `InvertedArray<T>` its objects are stored as one column per field: `long[]`, `double[]`, `boolean[]`, or `Object[]` for strings and enums. `new T(...)` outside an array is still an ordinary object.
- Columns hold `int`, `float`, `bool`, `string` and enums without payloads. Other field types give `E_INVERTED_FIELD`.
- The array has `size`, `push`, `add`, `set`, `pop`, `reserve`, `erase_swap(i)`, `snapshot(i)`, `rows[i]` and `InvertedArray<T>.with_capacity(n)`. `get` gives `E_INVERTED_ESCAPE`, because a stored row has no object of its own; `snapshot(i)` copies one out.
- A loop lends each row. A row that is used after rows were removed, replaced or moved gives `E_INVERTED_ROW`.
- An ordinary class of the same file may be used with `InvertedArray<T>` too. Within one file a class has one kind of array: `Array<T>` of an inverted class gives `E_INVERTED_COLLECTION`.
- Parents, `abstract` and actors are refused (`E_INVERTED_PARENT`, `E_INVERTED_SYNTAX`, `E_INVERTED_ACTOR`). An actor can hold an object with an `InvertedArray` in its state.
- `push` and `add` also take the field values of a new row, as in `ps.push(1, 2)`, when the class has no constructor or the element is a struct.

### Structs and impl blocks

```text
define inverted struct Point as
    let x: int;
    let y: int;
end

impl Point as
    pub mtd total(): int { return self.x + self.y; }
    pub mtd shift(int by): void { self.x = self.x + by; return; }
end

const mut ps = new InvertedArray<Point>();
ps.push(Point{y: 2, x: 1});
ps.push(3, 4);
ps[0].shift(10);
```

- A literal gives every field once, in any order, and its values are computed in the order in which they are written. `new Point(...)` and a missing, unknown or repeated field give `E_STRUCT`.
- The file that declares a struct uses all its fields. Another file uses only `pub` fields, so it can write a literal only if every field is `pub`. Such a literal needs the struct imported by name: `import struct Point from "./lib.atto";`. Structs with the earlier rules cannot be imported, and two of them with the same fields are still interchangeable.
- `impl Owner as ... end` adds `mtd` methods to a class or struct of the same file, before or after it, in one or more blocks. The block of a generic class repeats its type parameters: `impl Pair<T, U> as`. Anything else gives `E_IMPL`.
- A struct that is inverted, used with `InvertedArray`, has an `impl` block or `implements`, or has a field with `pub`, `let` or `val`, is checked as a class that only has fields: a field without `let` cannot be assigned, and a field that owns something cannot be moved out alone. Other structs keep their earlier rules, where a writable struct has writable fields.
- Generic structs are refused.

Tests: `NominalStructTest`, `InvertedClassGuestTest`, `InvertedRowsTest` and `InvertedAggregateAdmissionTest`.

Related: [Java DOP issue #211](https://github.com/ores-truffle-oreslang/oreslang-source.java/issues/211), existing native `DopLayout.hpp` (AoS/SoA/AoSoA) and `DopKernelIR.hpp` (typed CPU + generated GPU kernels).

## Principle

Logical row API does **not** imply a row-wise physical object. `inverted class` declares a **nominal, class-like row API whose owning collection defaults to SoA**. It does not silently change `Array<Foo>` layout, allocate one JVM/OS heap object per row, provide pointer-stable physical addresses, or give automatic vectorization/GPU execution.

## Surface syntax of the full contract — handles and `columns` are not yet executable

```oreslang
define inverted class Particle as
    float x;
    float y;
    float vx;
    float vy;

    move(float dt): void {
        self.x += self.vx * dt;
        self.y += self.vy * dt;
    }
end

let particles = InvertedArray<Particle>.with_capacity(100000);
let h = particles.push(Particle { x: 1.0, y: 2.0, vx: 3.0, vy: 4.0 });
particles[h].move(0.016);
let xs = rt mut borrow particles.columns.x;
```

Canonical grammar insertion: `class_decl = visibility "define" [ "abstract" | "inverted" ] "class" ...`. The stage-one semantic gate rejects `abstract inverted`, inherited/inheriting classes, overriding virtual dispatch, dynamic field layouts, and nontrivial field resources until ownership/destructor lowering exists. Import/export and static methods follow ordinary class visibility rules. No unqualified field widening or implicit AoS-to-SoA conversion.

## Physical storage / ABI

`InvertedArray<Particle>` owns `x[]`, `y[]`, `vx[]`, `vy[]` independently (column contiguous); all columns have identical live row count. No individual mutable `Particle` allocation is required. A row reference is a checked store+slot+generation handle (not a raw pointer); temporary row views are borrowed, nonescaping projections. A materialized single-row snapshot is a value, never a live mutable alias. `to_aos()` / `from_aos()` conversions are explicit and may copy.

The initial native reference admits only pointer-free arithmetic and enum scalar fields; fixed-size POD records remain deferred until the compiler can prove transitive pointer-freedom. Canonical booleans have 0/1 byte representation (no `vector<bool>` bit-proxy ABI). Strings, heap-owning/recursive objects, `Option<T>` tagging, nested flattening, alignment-sensitive FFI, and resource-owning destructors require independent representation decisions and tests.

`push` is all-or-nothing for logical row lengths even on allocation failure; `erase_swap` can reorder physical rows, but surviving handles follow their rows. Deleted handles must fail; reused slots must advance generation; no generation wraparound can resurrect a stale handle. Foreign-store handles fail. `erase_stable` is a distinct optional O(n) operation and must never be silently substituted.

The existing native `DopLayout.hpp` covers homogeneous-width POD geometry and remains authoritative for its current CPU/GPU kernel ABI. The new `DopInvertedColumns.hpp` is a CPU reference collection for **heterogeneous** trivial field types; it is not wired to LLVM IR or device dispatch and does not claim an ABI shared with Java yet.

## Native reference additions / specific limits

The native `InvertedColumns<Fields...>` model currently exposes `reserve(n)`, `push(...)`, `erase_swap(handle)`, `get<I>(handle)`, `set<I>(handle,value)`, `get_row(handle)`, `set_row(handle,...)`, and typed `borrow_read<I>()` / `borrow_write<I>()`. `get_row` and `set_row` take the same store lock to avoid exposing partially updated whole-row values. Resizing/reallocation and row changes are rejected while any field is loaned. Huge allocations can fail without changing logical row count or handle validity.

Owner IDs saturate rather than wrap, and slot generations never revive a stale handle. After owner destruction, a loan cannot issue a *new* span, though an existing raw C++ `span` may outlive its scope if host code misuses it. The source compiler must prohibit such escape; this C++ reference alone is **not** an actor-isolation or teardown-revocation proof.

[Native exact-source carrier audit #39182285383](https://github.com/scintilla-run-test/gleam-runner-conformance/actions/runs/39182285383): 4/4 GCC/Clang normal/ASan+UBSan matrix passed with exact file SHA verification, negative type admission, deterministic row property stress and concurrency cases. This is host-model evidence only, not full LLVM CMake/CTest or Java guest compilation evidence.

## Borrow and concurrency rules

A column view is zero-copy and tied to its owning store; compiler-enforced, nonescaping lifetime is mandatory. Read loans on a field may coexist; a write loan excludes all other same-field access. Disjoint columns may have independent write loans. Structural changes (push, erase, reorder, reserve/reallocate, close, ownership transfer) require quiescence across *all* columns; no suspension or `await` may extend an unsafe exclusive loan without an explicit proof. A raw host-language `span` must not escape its loan; the compiler is responsible for enforcing this when lowered to Oreslang.

A region/task privilege planner should eventually express `reads`, `writes`, `discards` and `reduces(op)`; unsound unknown aliases must serialize or be rejected. `critical` waiting must park the Oreslang task instead of blocking an actor/main/CONTROL scheduler carrier thread.

Each mutable collection has exactly one **owner domain**, which may be an ordinary stack/heap allocation, a structured Task scope, an actor-local arena, or an explicitly authorized shared domain. **Neither `InvertedArray<T>` nor columnar DOP requires an actor.** Disjoint borrowed columns or proven row partitions can be processed by ordinary `nb` Tasks while the owning world/collection remains live. Immutable `Arc<T>`-style shared buffers support zero-payload-copy clones; `share!` never creates mutable cross-actor pointers. Hot reload and teardown must revoke row handles and loans before reclaiming owning arenas; generations are also scoped to the store identity.

## DOP extensions / ordered roll-out

**P0, CPU correctness:** language keyword and AST metadata; admission diagnostics; typed owning `InvertedArray<T>`; member access and method lowering through row view; field loans; atomic push/erase; handle invalidation; class/struct interoperability tests.

**P1, optimizer-facing:** explicit `Region<T>` layouts (`soa`, `aosoa<N>`, `aos`, `auto`; defaults may not silently violate an inverted-class contract); zero-copy projections, disjoint partition proof, `for ... simd`, field-aware reductions, map/filter fusion, and explicit AoS snapshots. Per-column alignment, heterogeneous widths, AoSoA padding and overflow require checked descriptors before native/Java ABI parity.

**P2, heterogeneous compute:** `compute fnc` effect restrictions, placement, GPU-resident columns, tiling, sparse/gather/scatter, ECS-like joins, AoSoA, device transfer fences, NUMA scheduling and benchmarks; no implicit CPU fallback for unsupported GPU execution.


Actor-independent shared ownership, ECS and structured-task composition are specified in [SHARED_STORAGE_ECS_TASKS_V1.md](SHARED_STORAGE_ECS_TASKS_V1.md). That contract distinguishes zero-copy immutable sharing from exclusive parallel writes and actor-boundary admission.

## Required acceptance gates

1. Parser/formatter and canonical grammar positive cases; reject contradictory modifiers, malformed fields, unsupported inheritance, and use of inverted values without an owning store.
2. Java + LLVM source execution equivalence with AoS for insert, read, update, delete/reinsert, method dispatch, and snapshot conversion; never claim parity from host-only tests.
3. Overflow, allocation injection, bounds, moved/deleted/foreign handles, generation rollover, partial row initialization, logical length equality.
4. Field-sensitive borrow matrix (read/read, read/write, write/write, different columns), row/column view escape, `await`, `nb` task capture, actor crossing, and teardown races.
5. CTest/JUnit under real backend builds with thread sanitizer and ASan/UBSan where supported, property and fuzz tests, SIMD correctness before performance claims.
6. CPU AoS/SoA/AoSoA benchmarks on at least column-only and full-row workloads; GPU claims require actual device execution and transfer-inclusive measurements.

Treat individual checkmarks by stage. Native host-model success never implies guest source support.
