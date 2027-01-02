# Actor state migration blocks v1

A live actor keeps its state when it moves to a new version of its code. Fields
with the same name and type are carried, and a new field starts from its
literal. Anything else, such as a rename, a new type or a removed field, needs
an `upgrade from` block. The syntax and rules are in atto-spec,
`proposals/actor-upgrade-from-syntax-v1.md`.

```atto
define serial actor Counter as
  state {
    let int average = 0;
    let int sum = 0;
    let int count = 0;
  }

  upgrade from (int scratch, int count, int total) as |old, s| -> {
    s.sum = old.total;
    s.average = if old.count eq 0 then 0 else Integer.div_trunc(old.total, old.count) fi;
    drop! old.scratch;
  }

  downgrade to (int count, int scratch, int total) as |cur, s| -> {
    s.total = cur.sum;
    s.scratch = 5;
    drop! cur.average;
  }
  ...
end
```

- The header lists every field of the other version, in any order. Types are
  `int`, `bool`, `double`, `String`, an enum of the same file that holds only such
  values, `ActorRef<Name>`, and arrays (see below).
- `count` above is carried, because both versions have it with the same type.
- Every field of the version being read must be carried, used or dropped with
  `drop!`. Every field being built must be assigned or carried. In an upgrade it
  may also start from its literal, unless `on_start` replaces that literal: a
  hot upgrade never runs `on_start`.
- An expression may use constants, operators, `if`, and `Integer.div_trunc`,
  `rem`, `mod`, `bit_and`, `bit_or` and `bit_xor`. Nothing else can be called.

## Arrays

An `Array` or `InvertedArray` with the same name and type is carried, in any order of
the fields. A new one starts without elements, unless `on_start` uses it: then the
upgrade needs a block. In a block an array is used whole:

```atto
upgrade from (Array<String> words, InvertedArray<Row> rows, Array<int> log) as |old, s| -> {
  s.texts = take! old.words;            // moves it, once
  s.copy = copy! old.log;
  s.open = new InvertedArray<Row>();    // starts empty; [] works too
  drop! old.rows;                       // given up on purpose
}
```

Reading an element or the size in a block is refused (`E_UPGRADE_MIGRATE_IMPURE`). The
elements of an `Array` are `int`, `bool`, `double`, `String` or an enum without values.
An `InvertedArray` whose class gains or loses a field has another type.

## What happens at run time

- An `ActorRef` field keeps naming the same actor. The checkpoint holds only its
  position in a table that exists during this one upgrade, so bytes never give
  access to an actor. An actor with such a field cannot be a durable actor, and
  a move to another shard owner is rolled back.
- If a block fails, for example by dividing by zero, the actor keeps its old
  state and code.
- Going back to the older version runs the running version's `downgrade to`
  block, so writes made since the upgrade are kept.
- In a cohort (`AttoActorCohortV1`), a schema change with a way back can take
  part of the traffic and be rolled back, by hand or by the canary controller.
  Without a way back it must go from none to all, as before.

The build-time check in `AttoActorStateManifestV1` accepts a version whose
`upgrade from` block names exactly the previous fields.

## Message types

Message types are compared by name and full definition, down to the classes and
enums inside them. Actor addresses (`ActorRef<T>`) are compared by the name in
`T` only. The type may change: queued messages that the new version cannot read
run on the old one first. See "Changed messages" in
[SOURCE_ACTOR_HOT_UPGRADE_V1.md](SOURCE_ACTOR_HOT_UPGRADE_V1.md).

## Limits

- Interfaces, `Object` and other message types without one fixed shape can only
  be upgraded to identical code. The build-time check does not load imports, so
  it treats an imported message type the same way.
- Truffle and the interpreter run these blocks. Direct ahead-of-time Java
  actor upgrades do not yet.

`AttoActorMigrationBlockTest` runs the same `.atto` files as the LLVM and
Cranelift compilers.
