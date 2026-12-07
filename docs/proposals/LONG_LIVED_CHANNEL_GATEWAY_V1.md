# Java channel gateway runtime integration v1

**Status: IMPLEMENTATION PLAN / NOT IMPLEMENTED.** This proposal targets the existing Java runtime. It deliberately reuses VmNioTcpListener, AsyncNioTcp, SourceActorPubSub, TcpPoolLeaseLedger, durable actor store/activation work and the shared TCP pool contract. It does not add a second socket pool or expose raw OS handles to guest code.

## Canonical design references

- [Language architecture proposal](https://github.com/atto-lang/atto-spec/pull/586)
- [Shared session/channel contract](https://github.com/atto-lang/atto-common-source/pull/287)
- [Cross-backend conformance registry](https://github.com/atto-lang/atto-platform-conformance/pull/1561)

## AttoCo deployment references

- [Control-plane connection gateway intent #10](https://github.com/atto-co/atto-cloud-control-plane.rs/pull/10).
- [Network ingress contract #5](https://github.com/atto-co/atto-network.rs/pull/5).
- [AWS/GCP infrastructure blueprint #3](https://github.com/atto-co/atto-infra/pull/3).

## 1. Current host foundations and gaps

Existing relevant host components:
- VmNioTcpListener: supervisor-owned, nonblocking accept path with bounded connection/operation counts; current public bind helper is loopback-only.
- AsyncNioTcp: nonblocking async connection reads/writes and affine ownership; current listener path is numeric loopback-only and does not itself provide a public TLS terminator.
- SourceActorPubSub: typed actor-group/topic subscription foundation, with authority and membership checks.
- TcpPoolLeaseLedger / shared TCP pool contracts: actor/incarnation/epoch/partition-fenced leases, trusted physical socket ownership and retirement.
- Durable actor store and durable activation wake claims: durable inbox admission plus external wake obligation; this is a separate queue-worker work-plane primitive.

These components do not yet form a production channel gateway. In particular, current loopback listener restrictions must not be bypassed, host TCP tests do not prove guest server behavior, and the durable activation wake store is not an AWS/GCP queue adapter.

## 2. Runtime topology

1. A deployment-level supervisor receives an immutable ListenerConfig from trusted host configuration.
2. A network admission service checks bind address/port, NET capability, public/private exposure, TLS profile, tenant policy, max connections and process resource budgets.
3. Only the supervisor opens the physical listener. Actor turns do not bind listeners.
4. Each accepted connection is assigned to exactly one ConnectionSession owner. The raw socket or split affine halves never enter a shared actor map.
5. A ChannelActor per tenant/channel or partition owns queue subscription and routing policy. It can serve many sessions via revocable session capabilities.
6. The channel adapter writes requests to SQS/Pub/Sub or a provider-neutral durable work interface. Worker activation is managed by provider event sources.
7. Worker results return through a durable reply route and are matched against session ID, request ID, tenant and current connection epoch.
8. Session writer sends bounded ordered frames. If the client is gone or the epoch is stale, the result is retained, expired or dead-lettered by explicit policy.

## 3. Proposed host interfaces (not guest syntax)

- ListenerSupervisor.open(ListenerConfig, IngressCapability) -> ListenerHandle
- ListenerSupervisor.accept(ListenerHandle) -> accepted affine socket capability
- SessionRegistry.register(authenticatedPrincipal, channel, socketOwner) -> SessionLease
- SessionRegistry.send(SessionLease, ReplyEnvelope) -> bounded Result
- SessionRegistry.revoke(SessionLease) -> retirement receipt after physical I/O quiescence
- WorkerDispatch.enqueue(RequestEnvelope, DurableAcceptance) -> AdmissionReceipt
- WorkerDispatch.claim/reconcile/settle are provider adapter operations, not actor guest callbacks.

A ListenerConfig is host-supplied and immutable for one listener generation. It includes endpoint/bind profile, trusted TLS termination profile, allowed protocols, frame/message limits, backlog, max connections, max pending operations, tenant policy and drain deadline. Guest code cannot choose arbitrary bind addresses, queue URLs, worker URLs or TLS key material.

## 4. Lifecycle and race requirements

- Listener: NEW -> BINDING -> ACCEPTING -> DRAINING -> CLOSED.
- Session: AUTHENTICATING -> ACTIVE -> DRAINING -> CLOSED.
- Channel: STARTING -> READY -> DEGRADED -> DRAINING -> STOPPED.
- Session and channel references carry nonwrapping generations. Reconnect creates a new connection epoch even if the logical session is resumed.
- A worker result may write only if the session lease, tenant scope, request ID and connection epoch are current.
- Exactly one reader parses a raw stream; exactly one writer serializes frames. ActorGroup membership does not grant access to the physical socket.
- Stop/cancel must not free a socket, byte buffer or session slot until all pending readiness operations and completions have retired.
- Duplicate wake, queue message and worker invocation are expected. Stable request/idempotency keys are mandatory.
- A channel may pull/forward only within downstream session/queue credits. Never use an unbounded actor mailbox as a broker buffer.

## 5. TLS and public ingress

The current loopback-only listener remains unchanged until a security-reviewed public-ingress design is implemented. Initial production deployment may terminate TLS at a trusted NLB/ingress proxy or service mesh; identity must be re-established through mTLS or a cryptographically trusted identity mechanism. Never trust arbitrary X-Forwarded-For, X-Forwarded-Proto, tenant headers or user-supplied connection metadata.

If TLS terminates inside the Java runtime in a later phase, TLS engine, keys, peer certs and handshake buffers remain host-only transport state. Guest actors receive authenticated principal/scoped capabilities, not TLS key objects or raw socket handles.

## 6. Queue adapters

### AWS

- Listener deployment: long-running ECS/Fargate service or EKS pod behind NLB.
- Request path: ChannelActor -> SQS durable queue -> SQS event source mapping -> Lambda.
- Reply path: Lambda -> reply queue/topic or durable result store -> ChannelActor -> current SessionLease.
- NLB TCP idle timeout is configurable 60–6000 seconds (default 350); align target ENI TCP established timeout and heartbeat/keepalive policy.
- API Gateway WebSocket is an alternative managed edge with documented 2-hour maximum connection lifetime and 10-minute idle timeout; it is not an unlimited raw TCP endpoint.

### Google Cloud

- Raw TCP listener deployment: GKE or Compute Engine behind external TCP load balancing.
- WebSocket alternative: Cloud Run requests are subject to request timeout (currently up to 60 minutes); reconnect is mandatory and session affinity is best effort.
- Request path: ChannelActor -> Pub/Sub -> authenticated push subscription -> Cloud Run service/function.
- Reply path: worker -> reply topic -> resident Atto listener/ChannelActor -> current SessionLease.
- Cross-instance fanout needs Pub/Sub, Memorystore Redis or equivalent external shared infrastructure, never another instance's in-memory channel state.

The two queue-consumption modes are distinct and selectable per subscription/consumer group:

- **Provider-managed activation:** SQS event source mapping invokes Lambda, or Pub/Sub push invokes Cloud Run. Atto ChannelActor publishes the durable request and routes reply results. No Atto queue poller is required.
- **Atto-resident pull dispatcher:** one long-lived ChannelActor per configured queue/channel/partition pulls bounded deliveries and forwards them to the approved worker. This is the specialized Atto listener/mostly-passthrough deployment. It requires an independently managed minimum of one live dispatcher placement and cannot be suspended or scaled to zero while pull consumption is promised. AWS uses bounded SQS long-poll + asynchronous Lambda/worker handoff; GCP uses Pub/Sub pull + authenticated Cloud Run dispatch. Source visibility/ack leases are extended only while bounded work is in flight, and the source message is ACKed only after durable next-hop acceptance. Worker effect completion and client reply delivery remain separate receipts.
- Do not enable a provider event-source/push consumer and an Atto puller against the same subscription unless competing-consumer behavior is explicitly intended and covered by the conformance tests.

The raw TCP listener minimum and queue-dispatcher minimum are separate deployment controls. An API Gateway or Cloud Run WebSocket edge may own the physical client session while a separate Atto ChannelActor remains resident as the queue puller.

The provider client/adapter must define acknowledgement, ordering, retry, maximum delivery, idempotency and result retention. A generic WorkerDispatch interface cannot claim identical provider semantics.

## 7. Incremental implementation plan

**J0 — Host topology and contract**
- Add ListenerConfig and typed result/receipt definitions.
- Preserve loopback-only existing listener API; add tests proving untrusted actor code cannot widen its bind.
- Add SessionRegistry state model with owner shard and connection epoch.
- Add bounded request/reply envelope and quota checks.

**J1 — Loopback integration**
- Use current VmNioTcpListener to accept loopback connections.
- Route one socket to one session owner.
- Use real loopback tests for ordered full-duplex session I/O and session retirement.
- Build a ChannelActor test with multiple sessions and isolated channels.

**J2 — Durable worker bridge**
- Add provider-neutral durable request/reply adapter SPI.
- Integrate the durable activation outbox only for wake obligations; do not equate wake ACK with queue delivery or worker result.
- Test duplicate delivery, worker timeout/uncertain outcome, reply correlation and reconnect epochs.

**J3 — Public ingress**
- Add remote bind only through a supervisor-approved deployment capability and security-reviewed address/TLS policy.
- Test mTLS/identity, host/header spoofing, origin/channel policy, quotas and drain.
- Preserve NETWORK capability checks and fail closed when public ingress is unsupported.

**J4 — Provider adapters**
- AWS: SQS producer plus provider-managed Lambda event-source mode and separate Atto-resident SQS pull/async-Lambda dispatch mode.
- GCP: Pub/Sub publisher plus push-triggered Cloud Run mode and separate Atto-resident Pub/Sub pull/Cloud Run dispatch mode.
- Both modes require provider-specific ACK/visibility/deadline, retry, idempotency and handoff receipt contracts.
- Contract tests for retry/ack/ordering/duplicate behavior; actual cloud integration receipts are separate from local loopback tests.

## 8. Required tests

- Listener config cannot be constructed by actor guest turns.
- Loopback-only API still rejects non-loopback bind.
- Multiple sessions attach to one channel without socket sharing.
- Two channels with same name but different tenant scope remain isolated.
- Full-duplex concurrent logical producers are serialized by one session writer.
- Slow reader drives credits to zero without unbounded allocation.
- Oversized/truncated frame fails before large allocation and poisons the session.
- Duplicate work delivery applies one effect under stable idempotency key.
- Old worker result after reconnect is rejected by connection epoch.
- Stop/drain waits for socket read/write completion and buffer pins.
- Queue acceptance, worker completion and client delivery are distinct receipts.
- Exact compiled guest execution for each claimed target; host loopback alone is not guest parity.

## 9. Backend parity boundary

This Java PR is a first host/runtime integration target, not a parity claim:
- LLVM: nonblocking TCP/readiness and shared TCP pool components exist; public listener/connection ownership still requires native proof.
- .NET: TCP pool and lease-ledger pieces exist; listener/session admission is a separate gate.
- Forge: SocketBroker currently adopts trusted, already-connected TCP sockets only; it does not bind/listen/accept or connect guest code.
- Wasm: browser/worker WebSocket host bridges are a different profile; no arbitrary public raw TCP listener claim.
- Cranelift/Rust/Wasmtime: profile-specific host transport capability and guest receipts required.

No backend is promoted by this document or by Java host tests.
