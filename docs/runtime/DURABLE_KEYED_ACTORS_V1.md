# Durable keyed actors v1

`AttoDurableKeyedActorsV1` runs one actor per key and keeps its state in storage,
so a key survives the loss of the process that owned it. Use
`AttoKeyedActorShardsV1` instead when state may be lost with its owner: it is
faster and moves live actors in memory.

Both are host APIs. Neither is reachable from Atto source, and `define durable
actor` is not lowered to this table yet.

## What it guarantees

It follows [chapter 22 of the spec](https://github.com/atto-lang/atto-spec/blob/main/spec/22-persistent-actors-and-storage.md):
each message is one storage transaction.

1. `tell(key, deliveryId, message)` stores the message, then reports `OK`. A
   repeat with the same ID and contents reports `DUPLICATE` and does not run
   again. The same ID with other contents is an error.
2. The key runs one message at a time.
3. When the message is finished, one transaction marks it consumed and saves the
   new state and the outputs.
4. Only then do the outputs go to the sink, and the next message starts.

| Crash | What the next owner does |
|---|---|
| Before the transaction | Runs the message again, from the state saved before it |
| After it, before an output was delivered | Delivers the output; does not run the message again |
| After delivery, before that was recorded | Delivers the output again, with the same ID |

So state changes apply exactly once, and outputs arrive **at least once**. The
receiver should drop an output ID it has already seen.

A receive that waits at an `await` is still one transaction, at its end. Its
outputs are held back until then, so it must not wait for an answer to one of
them. The proposal for [one transaction per step](https://github.com/atto-lang/atto-spec/blob/main/proposals/durable-actor-step-transactions-v1.md)
would change that; it is not decided.

## Changing owner

The next owner reads the key from storage. Activating it raises the key's stored
epoch and reads its state in the same transaction. From then on, the previous
owner's writes are refused, even if it was only slow and not dead.

- `move` waits for running messages to finish. Messages are still accepted
  meanwhile, and run on the new owner.
- `takeOver` does not wait. A message that was running runs again.

Tables in different processes may share a store, and it keeps two of them from
both writing a key. Nothing here decides which one *should* own a shard.

## When a key stops

If its actor crashes, or storage fails or refuses a write, the key is `STOPPED`,
with a reason. Accepted messages stay in storage and new ones are still accepted.
It does not restart on its own: a message that always crashes would run forever,
and an owner that was replaced would take the key back.

`resume(key, RETRY)` continues from the saved state. `resume(key, DISCARD)` first
drops the message it stopped on. After a host restarts, call `RETRY` for the keys
that may have unfinished messages; any other key starts with its next message.

## Storage

`SqliteDurableActorStore` keeps everything in one file, in WAL mode with
`synchronous=FULL`, and `fullfsync` for macOS. A message costs one transaction to
accept, one to save, and one per output delivered. Writes are not grouped yet.

Payloads are dropped once a message is consumed or an output is acknowledged.
Their IDs stay, because they are what recognizes a repeat, so the file still
grows slowly with the number of messages.

`PostgresDurableActorStore` implements the same interface, but this table has not
been tested with it.

## Limits

- Messages and outputs are `int`, `double`, `bool` or `String`.
- State is what a hot-upgrade checkpoint supports: `int`, `bool` and `String`
  fields, whether or not the actor's methods declare `using state.read` or
  `using state.write`.
- State saved under another state schema stops the key. It is not migrated.
- Output from `on_start` is refused.
- Mail an actor sends straight to another actor is neither held back nor saved.
- A key's actor stays in memory once started.

## Evidence

`AttoDurableKeyedActorsGuestTest` runs compiled Atto actors on a real SQLite file:
restart, order, move, takeover, a replaced owner that commits late, crashes,
storage failures before and after the commit, and a waiting receive. One test
kills the owning process with SIGKILL at random moments and checks that every
accepted message was applied once and in order. Set `-Datto.durable.kills=N` for a
longer run and `-Datto.durable.seed=N` to repeat its timing choices.

SIGKILL does not show what a power loss would do.
