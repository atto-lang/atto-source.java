# Distributed actors v1: typed remote refs and explicit network-failure semantics

Status: **draft, first executable slice** (Java runtime plus deterministic
simulated network). Feature 8 of the 15 proposals.

## Principles

1. **Location is in the type.** `RemoteRef<M>` is not an `ActorRef<M>`. A
   send returns a sealed `SendOutcome` that must be matched, so a network
   partition can never masquerade as a slow local send.
2. **Uncertainty is explicit.**

   | Outcome | Processed? |
   | --- | --- |
   | `Delivered(seq)` | yes (acknowledged) |
   | `TimedOut(seq)` | **unknown**: retry with the same `seq` |
   | `Unreachable`, `Rejected`, `StaleIncarnation`, `ProtocolMismatch` | definitely not |

3. **Safe retries.** Frames carry (sender node, sender epoch, sequence).
   Receivers de-duplicate in a 1024-entry sliding window per stream.
   `sendWithRetry` resends with the *same* sequence, so retries are processed
   at most once.
4. **Incarnation fencing.** A ref names one actor incarnation. After a
   restart, old refs get `StaleIncarnation(current)` and never reach a
   different actor that shares the path. This matches the restart-from-stored-
   state supervision model.
5. **Pinned protocols.** A ref carries the protocol fingerprint it was typed
   against. A mismatch is rejected *before* the payload decoder runs.
6. **Fail-closed frames.** Versioned, bounded (64 KiB payload, 128-char
   names) and CRC32C-checksummed. Every single-bit flip is rejected (tested).

## Tests: `RemoteActorsV1Test` (7 cases, seeded `SimNetwork`)
Typed delivery; partition then `TimedOut`; heal then `Delivered`; unknown node
then `Unreachable`; **200 sends under 40% drop and 30% duplication with
retries: zero duplicate processing, and every acknowledged send processed**;
restart fencing; protocol mismatch without decoding; frame round trip plus
exhaustive bit-flip rejection; dedup window replay, epoch and age rules.

## Proposed AttoLang surface

```atto
val RemoteRef<OrderMsg> orders = cluster.lookup("orders", OrderMsg.protocol)?;
match orders.send(PlaceOrder(id, items)) {
  Delivered(_) => ok(),
  TimedOut(seq) => retry_later(seq),        // compiler requires this arm
  Unreachable(_) | Rejected(_) | StaleIncarnation(_) | ProtocolMismatch(_, _) => fail_fast(),
}
```

Remote payloads must be `Serializable` (not merely `Sendable`), and the
protocol fingerprint is derived from the message ADT at compile time.

## Next slices
1. Real transport (TCP/QUIC, using the existing NIO reactors) behind the same
   `Node` contract, with mutual TLS node identity.
2. Membership and failure detection (phi-accrual), plus remote supervision links.
3. Typed `ask` with deadline, returning `Reply | TimedOut | ...`.
4. Compile-time protocol fingerprints from message ADTs, and cross-backend
   wire conformance.
