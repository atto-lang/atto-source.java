# Actor state migration blocks v1

A live actor keeps its state when it moves to a new version of its code. Fields
with the same name and type are carried, and a new field starts from its
literal. Anything else, such as a rename, a new type or a removed field, needs
an `upgrade from` block. The syntax and rules are in atto-spec,
`proposals/actor-upgrade-from-syntax-v1.md`.

```atto
define serial actor Counter as
  let int average = 0;
  let int sum = 0;
  let int count = 0;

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
  `int`, `bool` and `String`.
- `count` above is carried, because both versions have it with the same type.
- Every field of the version being read must be carried, used or dropped with
  `drop!`. Every field being built must be assigned or carried. In an upgrade it
  may also start from its literal, unless `on_start` replaces that literal: a
  hot upgrade never runs `on_start`.
- An expression may use constants, operators, `if`, and `Integer.div_trunc`,
  `rem`, `mod`, `bit_and`, `bit_or` and `bit_xor`. Nothing else can be called.

## What happens at run time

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

An upgrade needs the same message type in both versions: its name and its full
definition, down to the classes and enums inside it. Changing a field of a class
that a message only contains is refused as a changed message ABI. Actor
addresses (`ActorRef<T>`) are compared by the name in `T` only.

## Limits

- Interfaces, `Object` and other message types without one fixed shape can only
  be upgraded to identical code. The build-time check does not load imports, so
  it treats an imported message type the same way.
- A new enum variant also refuses the upgrade. The old code keeps its queue; no
  queued message is converted or returned to its sender.
- Truffle and the interpreter run these blocks. Direct ahead-of-time Java
  actor upgrades do not yet.

`AttoActorMigrationBlockTest` runs the same `.atto` files as the LLVM and
Cranelift compilers.
