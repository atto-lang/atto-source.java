; Allocation-domain metadata is provenance, not live allocation authority.
; Abstract reference model only; JVM refinement is checked separately.
(set-logic QF_LIA)

; ROOT=0, ACTOR_LOCAL=1, ACTOR_PRIVATE=2, UNTRUSTED=3, RUNTIME_SHARED=4.
(declare-const metadataRuntime Int)
(declare-const metadataActor Int)
(declare-const metadataKind Int)
(declare-const currentRuntime Int)
(declare-const currentActor Int)
(declare-const hasCapability Bool)
(declare-const incarnationLive Bool)

(define-fun owned ((k Int)) Bool (and (<= 1 k) (<= k 3)))
(define-fun valid ((k Int) (a Int)) Bool
  (and (<= 0 k) (<= k 4) (ite (owned k) (> a 0) (= a 0))))
(define-fun canAllocate () Bool
  (and hasCapability incarnationLive
       (= metadataRuntime currentRuntime)
       (or (not (owned metadataKind)) (= metadataActor currentActor))))

(assert (valid metadataKind metadataActor))
(assert (> metadataRuntime 0))
(assert (> currentRuntime 0))
(assert (> currentActor 0))

; Metadata without an independently minted live capability grants no authority.
(push)
(assert (not hasCapability))
(assert canAllocate)
(check-sat)
(pop)

; A capability cannot launder authority across ActorRuntime boundaries.
(push)
(assert hasCapability)
(assert incarnationLive)
(assert (distinct metadataRuntime currentRuntime))
(assert canAllocate)
(check-sat)
(pop)

; Actor-owned capability cannot allocate for another actor.
(push)
(assert hasCapability)
(assert incarnationLive)
(assert (owned metadataKind))
(assert (distinct metadataActor currentActor))
(assert canAllocate)
(check-sat)
(pop)

; Retirement revokes allocation even when old metadata remains observable.
(push)
(assert hasCapability)
(assert (not incarnationLive))
(assert canAllocate)
(check-sat)
(pop)

; Positive control: matching live capability admits allocation.
(push)
(assert hasCapability)
(assert incarnationLive)
(assert (= metadataRuntime currentRuntime))
(assert (=> (owned metadataKind) (= metadataActor currentActor)))
(assert canAllocate)
(check-sat)
(pop)

; Mutation control: omitting runtime identity permits cross-runtime authority.
(push)
(assert hasCapability)
(assert incarnationLive)
(assert (distinct metadataRuntime currentRuntime))
(assert (or (not (owned metadataKind)) (= metadataActor currentActor)))
(check-sat)
(pop)
