# PR #538 allocation-domain refinement

The historical `ActorMemoryDomain` proposal in PR #538 is represented on the
current runtime by two deliberately separate mechanisms:

- `ActorRuntime.AllocationDomain` is unforgeable provenance metadata. It carries
  runtime, actor and domain-kind identity, but no allocation, release, transfer
  or serialization authority.
- `ActorMemorySlice`, `MemoryReservation`, `ActorNativeArena` and the runtime's
  mailbox/heap ledgers own physical admission and deterministic retirement.

This split is intentional. A domain value can survive suspension or actor
retirement for diagnostics without keeping storage alive and without becoming a
capability that can be sent to another actor. Runtime and actor identity checks
remain at the operations that actually allocate or transfer memory.

## Reconciled stack

The October allocation/proxy neighborhood was audited as one semantic stack:

`#537 -> #538 -> #541 -> #548 -> #549 -> #552`

PRs #537 and #541 supplied the allocation-domain and actor-local heap direction.
PRs #548, #549 and #552 are successive overlapping proxy integrations; their
old trees must not be merged independently. Current `main` already contains the
newer allocation-domain, arena, continuation and proxy architecture, so this
forward port adds a negative authority-surface gate instead of reviving the
obsolete parallel `ActorMemoryDomain` allocator.

## Required invariants

1. Domain identity is stable across carrier migration and stackless resume.
2. Cross-runtime lookup fails closed rather than falling back to root authority.
3. Mailman/control execution cannot masquerade as a guest allocation context.
4. Metadata has no public constructor and no allocation/transfer methods.
5. Metadata is neither `AutoCloseable` nor serializable and cannot be frozen for
   actor mail.
6. Physical allocation remains quota-checked and retirement-owned by the
   concrete slice/arena/ledger, never by the metadata token.

`ActorAllocationDomainTest` and `FormalOwnershipDomainModelCheckTest` are the
executable refinement checks for these boundaries.
