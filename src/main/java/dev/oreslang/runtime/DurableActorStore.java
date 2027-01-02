package dev.oreslang.runtime;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Experimental persistence port for durable actors, used by
 * {@link AttoDurableKeyedActorsV1}. ActorRuntime itself installs no
 * implementation. Storage drivers must provide atomic fencing,
 * inbox consumption, state CAS and outbox creation in ONE transaction.
 * Events and durable timers are deliberately outside this v0 API until their
 * typed payload and cancellation semantics are specified.
 *
 * <p>External side effects are NOT part of that transaction. Outbox dispatch
 * requires stable idempotency keys and receipt reconciliation.
 */
public interface DurableActorStore {
    record Address(String tenantId, String workflowId, String runId, String nodeId) {
        public Address {
            requireId(tenantId, "tenantId");
            requireId(workflowId, "workflowId");
            requireId(runId, "runId");
            requireId(nodeId, "nodeId");
        }
    }

    /** Bytes are encoded state, never host pointers, open handles or borrowed memory. */
    record Snapshot(int formatVersion, int stateSchemaVersion, String codeGeneration,
                    long stateVersion, byte[] encodedState) {
        public Snapshot {
            if (formatVersion != 0 || stateSchemaVersion < 0 || stateVersion < 0) {
                throw new IllegalArgumentException("invalid snapshot version");
            }
            requireId(codeGeneration, "codeGeneration");
            encodedState = Objects.requireNonNull(encodedState, "encodedState").clone();
        }

        @Override
        public byte[] encodedState() {
            return encodedState.clone();
        }
    }

    record Inbound(String deliveryId, byte[] payload) {
        public Inbound {
            requireId(deliveryId, "deliveryId");
            payload = Objects.requireNonNull(payload, "payload").clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }

    record Outbound(String intentId, String idempotencyKey, byte[] payload) {
        public Outbound {
            requireId(intentId, "intentId");
            requireId(idempotencyKey, "idempotencyKey");
            payload = Objects.requireNonNull(payload, "payload").clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }

    /** Snapshot and pending work read under the same acquired activation fence. */
    record Activation(long epoch, Snapshot snapshot, List<Inbound> inbox,
                      List<Outbound> pendingOutbox) {
        public Activation {
            if (epoch <= 0) throw new IllegalArgumentException("invalid activation epoch");
            Objects.requireNonNull(snapshot, "snapshot");
            inbox = List.copyOf(inbox);
            pendingOutbox = List.copyOf(pendingOutbox);
        }
    }

    /**
     * A turn is already computed under an actor-wide execution lease.
     * The store must reject old epochs, incompatible expected version,
     * and previously consumed delivery IDs.
     *
     * @param convertedFrom the code generation of the stored snapshot if this
     *     turn replaces it with one of another, else null. A store that does not
     *     support that must refuse the turn.
     */
    record Turn(Address address, long epoch, long expectedStateVersion,
                String consumedDeliveryId, Snapshot nextSnapshot,
                List<Outbound> outgoing, String convertedFrom) {
        /** A turn that keeps the stored snapshot's code generation. */
        public Turn(Address address, long epoch, long expectedStateVersion, String consumedDeliveryId,
                    Snapshot nextSnapshot, List<Outbound> outgoing) {
            this(address, epoch, expectedStateVersion, consumedDeliveryId, nextSnapshot, outgoing, null);
        }

        public Turn {
            Objects.requireNonNull(address, "address");
            if (epoch <= 0 || expectedStateVersion < 0 || expectedStateVersion == Long.MAX_VALUE) {
                throw new IllegalArgumentException("invalid turn fencing/version");
            }
            requireId(consumedDeliveryId, "consumedDeliveryId");
            Objects.requireNonNull(nextSnapshot, "nextSnapshot");
            if (nextSnapshot.stateVersion() != expectedStateVersion + 1) {
                throw new IllegalArgumentException("nonsequential state version");
            }
            outgoing = List.copyOf(outgoing);
            var ids = new HashSet<String>();
            var keys = new HashSet<String>();
            for (Outbound intent : outgoing) {
                if (!ids.add(intent.intentId()) || !keys.add(intent.idempotencyKey())) {
                    throw new IllegalArgumentException("duplicate outgoing intent identity/key");
                }
            }
        }
    }

    /** How many actors were saved by one code generation, and the state of one of them. */
    record SavedStates(String codeGeneration, long actors, byte[] sample) { }

    /**
     * How many messages that wait to run start with the same payload byte, and
     * the greatest of their payloads, compared as unsigned bytes.
     */
    record WaitingMessages(long messages, byte[] greatest) { }

    /**
     * A leased, revision-specific request to wake an actor placement.
     *
     * <p>The claim is an at-least-once control-plane hint, not a message
     * delivery lease and not permission to execute or mutate actor state.
     * The adapter acknowledges it only after its own durable activation or
     * wake admission has succeeded. The revision makes an old acknowledgement
     * unable to erase a newer enqueue obligation.</p>
     */
    record WakeClaim(Address address, long revision, String token) {
        public WakeClaim {
            Objects.requireNonNull(address, "address");
            if (revision <= 0) throw new IllegalArgumentException("invalid wake revision");
            requireId(token, "wake claim token");
            if (token.length() > 128) throw new IllegalArgumentException("wake claim token too long");
        }
    }

    int MAX_WAKE_CLAIM_BATCH = 256;

    /**
     * Claim pending durable activation obligations in stable order.
     *
     * <p>Claims expire using the storage authority's clock. A worker crash
     * therefore makes them eligible for retry without a process-local timer.
     * Implementations that do not support external wake dispatch fail closed.</p>
     */
    default List<WakeClaim> claimActivationWakes(int limit) {
        throw new UnsupportedOperationException("durable activation wake claims are not supported");
    }

    /**
     * Record that the external adapter durably accepted this activation/wake
     * request. It does not mean the actor ran or any message was acknowledged.
     * Returns false for an expired, superseded, already-settled or foreign claim.
     */
    default boolean acknowledgeActivationWake(WakeClaim claim) {
        throw new UnsupportedOperationException("durable activation wake claims are not supported");
    }

    /**
     * Release an exact claim after a known dispatch failure so it can be
     * retried immediately. A stale token cannot release a replacement claim.
     */
    default boolean releaseActivationWake(WakeClaim claim) {
        throw new UnsupportedOperationException("durable activation wake claims are not supported");
    }

    /** Whether the actor was ever provisioned here. A read or decode failure throws; it is not "no". */
    default boolean exists(Address address) {
        throw new UnsupportedOperationException("durable actor lookup is not supported");
    }

    /** The stored actors with this address prefix, by code generation. Only reads. */
    default List<SavedStates> savedStates(String tenantId, String workflowId, String runId) {
        throw new UnsupportedOperationException("durable actor summaries are not supported");
    }

    /** The unconsumed messages of the actors with this address prefix, by first payload byte. Only reads. */
    default List<WaitingMessages> waitingMessages(String tenantId, String workflowId, String runId) {
        throw new UnsupportedOperationException("durable actor summaries are not supported");
    }

    /** What waits for all actors with one address prefix: messages to run, and outputs to deliver. */
    record Backlog(long messages, long outputs) { }

    /** Only reads. */
    default Backlog backlog(String tenantId, String workflowId, String runId) {
        throw new UnsupportedOperationException("durable actor summaries are not supported");
    }

    /** Up to {@code limit} node IDs after {@code after}, in order, that another code generation saved. Only reads. */
    default List<String> savedByOthers(String tenantId, String workflowId, String runId, String codeGeneration,
                                       String after, int limit) {
        throw new UnsupportedOperationException("durable actor summaries are not supported");
    }

    /** A pass over old messages: it goes on after one message number, up to the last one. */
    record ReceiptPass(long after, long last) { }

    /**
     * Note the time, in Unix milliseconds, and begin a pass over the messages accepted until
     * {@code acceptedUntil}. Their age is only known between two notes. Null if this store
     * keeps receipts for ever.
     */
    default ReceiptPass beginReceiptPass(long now, long acceptedUntil) {
        return null;
    }

    /**
     * Look at the next {@code limit} messages. Remove the receipts of those that have run and whose
     * outputs were acknowledged, with these outputs. Outputs are found by the intent IDs
     * {@code {delivery ID}/...}. Returns the rest of the pass, or null at its end.
     */
    default ReceiptPass forgetReceipts(String tenantId, String workflowId, String runId, ReceiptPass pass, int limit) {
        return null;
    }

    /**
     * Replace the state by the same state in another code generation, without
     * consuming a message. Like commitTurn, it requires the epoch, and that the
     * stored state has the version before {@code next} and the generation
     * {@code convertedFrom}.
     */
    default void convert(Address address, long epoch, Snapshot next, String convertedFrom) {
        throw new UnsupportedOperationException("durable state conversion is not supported");
    }

    /**
     * Keep what a code generation's state looks like, for a later version that
     * converts it. No change if it is already there.
     */
    default void describeState(String codeGeneration, String descriptor) {
        throw new UnsupportedOperationException("durable state descriptions are not supported");
    }

    /** What {@link #describeState} kept, or null. */
    default String stateDescription(String codeGeneration) {
        throw new UnsupportedOperationException("durable state descriptions are not supported");
    }

    /** Provision an actor with its initial state. False, and no change, if it already exists. */
    default boolean bootstrap(Address address, Snapshot initial) {
        throw new UnsupportedOperationException("durable actor provisioning is not supported");
    }

    /** Atomically increments a persisted activation epoch before admitting guest work. */
    Activation activate(Address address);

    /** Idempotent durable ingestion. Must work even while the actor is dormant. */
    boolean enqueue(Address address, Inbound message);

    int MAX_PULL_BATCH = 256;

    /**
     * Read a bounded FIFO prefix for the current active placement. This is the
     * operation an already-running actor uses after an external wake nudge.
     * It does not lease or consume rows; commitTurn is the only consume path.
     * The scheduler must serialize actor turns; concurrent pulls may observe the
     * same uncommitted prefix, and only the fenced commit can consume a delivery.
     */
    default List<Inbound> pullPending(Address address, long epoch, int limit) {
        throw new UnsupportedOperationException("durable inbox pull is not supported");
    }

    /**
     * Consume delivery ID, write the next snapshot, and insert outbox intents
     * atomically. Events/timers will be added when their contract is pinned.
     * A stale activation MUST fail without mutating storage.
     */
    long commitTurn(Turn turn);

    /** Requires scheduler quiescence before releasing the activation lease. */
    void hibernate(Address address, long epoch);

    /** Durable receipt update. Must be idempotent and reject stale epochs. */
    boolean acknowledge(Address address, long epoch, String intentId, String receiptId);

    private static void requireId(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
