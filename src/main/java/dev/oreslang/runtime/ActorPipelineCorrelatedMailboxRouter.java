package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * Integration of the checked route ledger and real ActorRuntime mailboxes.
 *
 * <p>The default construction mode is host/supervisor-only and preserves the
 * original no-scheduler registration rule. The compiler may opt into a
 * separate source-root mode for a checked ActorStream topology; that mode
 * still rejects actor turns, Mailman CONTROL turns, force-cancel hooks and
 * foreign/non-SHARED actor bindings.</p>
 *
 * <p>Each successful hop enqueues the ordinary typed payload while its
 * immutable route frame and matching turn authority travel on the VM's
 * separate envelope metadata lane. Guest actors never construct, deserialize
 * or select these capabilities. A turn without a routed envelope cannot gain
 * routing authority by guessing an actor name or route identifier.</p>
 *
 * <p>PRIVATE/UNTRUSTED transfer remains unsupported.</p>
 */
final class ActorPipelineCorrelatedMailboxRouter<M>
        implements ActorRuntime.PipelineTurnAuthority {
    record Correlation(long generation, long flowId, long routeId, String receiver) { }

    record Admission(
            int edgeIndex, String target, long flowId, long routeId,
            boolean admitted, RuntimeException failure) {
        Admission {
            if (edgeIndex < 0) throw new IllegalArgumentException("negative edge index");
            Objects.requireNonNull(target);
            if (admitted == (failure != null))
                throw new IllegalArgumentException("admission requires exactly one outcome");
        }
    }

    private final ActorRuntime owner;
    private final ActorPipelineRoutePlan graph;
    private final ActorPipelineRouteSession session;
    /** Optional cooperative membership *selector*, never a source of new
     * graph edges, return authority, or cancellation rights. */
    private final ActorRuntime.ActorGroup routingGroup;
    /** Snapshot identity changes on membership mutation. Cache only
     * derivative recipient eligibility, never any guest route authority. */
    private static final class GroupEligibleSnapshot {
        final Set<ActorRuntime.ActorId> members;
        final Set<String> enabledNames;
        GroupEligibleSnapshot(Set<ActorRuntime.ActorId> members, Set<String> enabledNames) {
            this.members = members;
            this.enabledNames = enabledNames;
        }
    }
    private volatile GroupEligibleSnapshot cachedGroupEligibility;
    private final Map<String, ActorRuntime.ActorRef<M>> targets;
    private final Map<ActorRuntime.ActorId, String> identities;
    private final Map<ActorPipelineRoutePlan.Edge, Integer> edges;
    private final boolean sourceRootRegistration;
    // Host retirement has exclusive publication authority. A guest actor
    // must never PARK its carrier waiting for this host-controlled gate.
    private final ReentrantReadWriteLock publicationGate =
            new ReentrantReadWriteLock(true);

    ActorPipelineCorrelatedMailboxRouter(
            ActorRuntime runtime,
            ActorPipelineRoutePlan plan,
            Map<String, ActorRuntime.ActorRef<M>> bindings,
            long generation, int maxActiveFrames) {
        this(runtime, plan, bindings, generation, maxActiveFrames, null);
    }

    /** Supervisor-installed group policy. Only actual group members that
     * are also connected graph targets may receive selected DATA. */
    ActorPipelineCorrelatedMailboxRouter(
            ActorRuntime runtime,
            ActorPipelineRoutePlan plan,
            Map<String, ActorRuntime.ActorRef<M>> bindings,
            long generation, int maxActiveFrames,
            ActorRuntime.ActorGroup group) {
        this(runtime, plan, bindings, generation, maxActiveFrames, group, false);
    }

    ActorPipelineCorrelatedMailboxRouter(
            ActorRuntime runtime,
            ActorPipelineRoutePlan plan,
            Map<String, ActorRuntime.ActorRef<M>> bindings,
            long generation, int maxActiveFrames,
            boolean sourceRootRegistration) {
        this(runtime, plan, bindings, generation, maxActiveFrames, null, sourceRootRegistration);
    }

    private ActorPipelineCorrelatedMailboxRouter(
            ActorRuntime runtime,
            ActorPipelineRoutePlan plan,
            Map<String, ActorRuntime.ActorRef<M>> bindings,
            long generation, int maxActiveFrames,
            ActorRuntime.ActorGroup group,
            boolean sourceRootRegistration) {
        owner = Objects.requireNonNull(runtime);
        this.sourceRootRegistration = sourceRootRegistration;
        if (sourceRootRegistration) owner.requireSourcePipelineRegistrationAuthority();
        else owner.requirePipelineRegistrationHostAuthority();
        graph = Objects.requireNonNull(plan);
        if (group != null) {
            if (!group.ownedByRuntime(owner))
                throw new SecurityException("routing group belongs to a foreign runtime");
            group.pipelineMemberSnapshot(); // must be live at registration
        }
        routingGroup = group;
        Objects.requireNonNull(bindings);
        Set<String> required = new HashSet<>();
        Map<ActorPipelineRoutePlan.Edge, Integer> indexed = new HashMap<>();
        for (int i = 0; i < plan.edges().size(); i++) {
            var edge = plan.edges().get(i);
            required.add(edge.source());
            required.add(edge.target());
            if (indexed.putIfAbsent(edge, i) != null)
                throw new IllegalArgumentException("duplicate graph edge");
        }
        if (!required.equals(bindings.keySet()))
            throw new IllegalArgumentException("pipeline bindings must cover exactly the graph");
        Map<String, ActorRuntime.ActorRef<M>> bound = new HashMap<>();
        Map<ActorRuntime.ActorId, String> reverse = new HashMap<>();
        for (String instance : required) {
            var ref = Objects.requireNonNull(bindings.get(instance));
            if (sourceRootRegistration) owner.requireSharedSourcePipelineBinding(ref);
            else owner.requireSharedPipelineBinding(ref);
            if (reverse.putIfAbsent(ref.id(), instance) != null)
                throw new IllegalArgumentException("duplicate bound actor identity");
            bound.put(instance, ref);
        }
        targets = Map.copyOf(bound);
        identities = Map.copyOf(reverse);
        edges = Map.copyOf(indexed);
        var recipients = new HashMap<String, ActorRuntime.ActorId>();
        for (var binding : targets.entrySet())
            recipients.put(binding.getKey(), binding.getValue().id());
        session = new ActorPipelineRouteSession(
                plan, generation, maxActiveFrames, recipients);
    }

    /**
     * A selection and its actual mailbox publication share a nonblocking
     * read lease. If CLOSE is waiting, do not park an actor's physical carrier
     * and do not publish a DATA envelope after the terminal barrier.
     */
    private <R> R inLiveGeneration(Supplier<R> action) {
        var read = publicationGate.readLock();
        if (publicationGate.hasQueuedThreads() || !read.tryLock()) {
            throw new IllegalStateException("pipeline retirement is pending");
        }
        try {
            if (session.closed()) {
                throw new IllegalStateException("pipeline generation is retired");
            }
            return action.get();
        } finally {
            read.unlock();
        }
    }

    /** The ONLY entry to a new flow: an authorized supervisor-selected root. */
    void ingress(String root, M message) {
        if (sourceRootRegistration) owner.requireSourcePipelineRegistrationAuthority();
        else owner.requirePipelineRegistrationHostAuthority();
        inLiveGeneration(() -> {
            Objects.requireNonNull(message, "pipeline payload");
            // Verify the root before reserving a frame or publishing any mail.
            graph.requireIngressRoot(root);
            var frame = session.ingress(root);
            try {
                owner.sendWithPipelineFrame(targets.get(root), message, frame, this);
            } catch (RuntimeException failed) {
                if (ActorPipelineRouteSession.wasMailboxPublished(frame)) {
                    // Root DATA has already entered the mailbox. Never
                    // retire its frame or represent this as retryable ingress.
                    // A supervisor must reconcile the admitted message.
                    throw new IllegalStateException(
                            "pipeline ingress DATA already published; retry is unsafe",
                            failed);
                }
                ActorPipelineRouteSession.retireDelivered(frame);
                throw failed;
            } catch (Error fatal) {
                if (!ActorPipelineRouteSession.wasMailboxPublished(frame))
                    ActorPipelineRouteSession.retireDelivered(frame);
                throw fatal;
            }
            return null;
        });
    }

    private ActorPipelineRouteSession.MailFrame current() {
        var frame = owner.currentPipelineRouteFrame();
        if (frame == null) {
            throw new SecurityException(
                    "pipeline operation requires a routed ActorMail envelope");
        }
        var actorId = ActorRuntime.currentActorId()
                .orElseThrow(() -> new SecurityException("missing current actor"));
        var actual = identities.get(actorId);
        if (actual == null || !actual.equals(frame.receiver()))
            throw new SecurityException("pipeline route frame receiver is not executing");
        session.requireLive(frame);
        return frame;
    }

    /** The group is snapshotted at selection, not on delivery or reply.
     * A join/leave affects future selections only. A stopped destination
     * still reports a real per-edge mailbox admission failure. */
    private Set<String> groupEligible(String source) {
        // Source edge validation is performed by the caller's immutable DAG
        // lookup. Only graph-bound targets are ever present in this cache.
        if (routingGroup == null) return targets.keySet();
        var members = routingGroup.pipelineMemberSnapshot();
        var cached = cachedGroupEligibility;
        if (cached != null && cached.members == members)
            return cached.enabledNames;
        // Compute at most once per observed membership snapshot per router.
        // Concurrent writers may duplicate this pure work, never publish
        // an unverified target or mutate an already-read immutable view.
        var names = new HashSet<String>();
        for (var entry : targets.entrySet())
            if (members.contains(entry.getValue().id()))
                names.add(entry.getKey());
        var ready = Set.copyOf(names);
        cachedGroupEligibility = new GroupEligibleSnapshot(members, ready);
        return ready;
    }

    private List<ActorPipelineRoutePlan.Edge> selectedGroupEdges(
            String source, Set<String> requested) {
        var edges = graph.forwardAll(source);
        // Legacy static fanout stays allocation-light; ActorGroup selection
        // is completely optional, not an extra broker in the hot path.
        if (routingGroup == null && requested == null) return edges;
        if (requested != null && requested.isEmpty())
            throw new IllegalArgumentException("selective fanout requires targets");
        var active = groupEligible(source);
        if (requested != null) {
            var connected = new HashSet<String>();
            for (var edge : edges) connected.add(edge.target());
            for (var name : requested) {
                if (!connected.contains(name))
                    throw new SecurityException("selected target is not a connected graph edge");
                if (!active.contains(name))
                    throw new IllegalStateException(
                            "selected actor is not an active ActorGroup member");
            }
        }
        var selected = new ArrayList<ActorPipelineRoutePlan.Edge>();
        for (var edge : edges)
            if (active.contains(edge.target())
                    && (requested == null || requested.contains(edge.target())))
                selected.add(edge);
        if (selected.isEmpty())
            throw new IllegalStateException("no eligible ActorGroup graph recipients");
        return List.copyOf(selected);
    }

    /** Read-only host observability; never an authority-bearing route handle. */
    Correlation currentCorrelation() {
        var frame = current();
        return new Correlation(
                frame.generation(), frame.flowId(), frame.routeId(), frame.receiver());
    }

    int outstanding() { return session.outstanding(); }

    /**
     * Single-destination routing is one-shot per authenticated inbound frame.
     * Retire the source only after mailbox publication succeeds, so a failed
     * selector/admission can be handled without silently consuming the turn,
     * while a successful first send cannot be replayed to emulate fan-out.
     */
    void forward(M value) {
        inLiveGeneration(() -> {
            var source = current();
            Objects.requireNonNull(value, "pipeline payload");
            ActorPipelineRouteSession.MailFrame child;
            if (routingGroup == null) {
                child = session.forward(source);
            } else {
                var edges = selectedGroupEdges(source.receiver(), null);
                if (edges.size() != 1)
                    throw new IllegalArgumentException(
                            "ambiguous group forward; use selective fanout or round robin");
                child = session.forwardTo(source, edges.getFirst().target());
            }
            sendChild(source, child, value);
            ActorPipelineRouteSession.retireDelivered(source);
            return null;
        });
    }

    void forwardRoundRobin(M value) {
        inLiveGeneration(() -> {
            var source = current();
            Objects.requireNonNull(value, "pipeline payload");
            var child = routingGroup == null
                    ? session.forwardRoundRobin(source)
                    : session.forwardRoundRobinEligible(
                            source, groupEligible(source.receiver()));
            sendChild(source, child, value);
            ActorPipelineRouteSession.retireDelivered(source);
            return null;
        });
    }

    void forwardTo(String target, M value) {
        inLiveGeneration(() -> {
            var source = current();
            Objects.requireNonNull(value, "pipeline payload");
            if (routingGroup != null && !groupEligible(source.receiver()).contains(target))
                throw new IllegalStateException(
                        "target is not an active ActorGroup graph member");
            sendChild(source, session.forwardTo(source, target), value);
            ActorPipelineRouteSession.retireDelivered(source);
            return null;
        });
    }

    void forwardByKey(String key, M value) {
        inLiveGeneration(() -> {
            var source = current();
            Objects.requireNonNull(value, "pipeline payload");
            // Stable-key selection uses the immutable graph's strict UTF-8
            // contract. Do not silently rehash a key across a changing
            // group: fail closed if its designated actor is no longer active.
            if (routingGroup != null) {
                var edge = graph.forwardByKey(source.receiver(), key);
                if (!groupEligible(source.receiver()).contains(edge.target()))
                    throw new IllegalStateException(
                            "key-selected actor is not an active ActorGroup member");
            }
            sendChild(source, session.forwardByKey(source, key), value);
            ActorPipelineRouteSession.retireDelivered(source);
            return null;
        });
    }

    /** A typed host reply travels exactly ONE edge upstream along the
     * immutable original route. At fan-in, distinct branches retain their
     * different paths and cannot accidentally reply through the other worker.
     * A full origin reply is composed of these hops; source self.reply is
     * not enabled until compiler-owned backward message handlers exist. */
    void backward(M value) {
        inLiveGeneration(() -> {
            Objects.requireNonNull(value, "pipeline payload");
            var source = current();
            var child = session.returnOneHop(source);
            sendReturnChild(source, child, value);
            return null;
        });
    }

    /** Direct response to the authenticated flow origin. The destination is
     * derived from the sealed route path and is never caller-selected. */
    void reply(M value) {
        inLiveGeneration(() -> {
            Objects.requireNonNull(value, "pipeline reply payload");
            var source = current();
            var child = session.returnToOrigin(source);
            sendReturnChild(source, child, value);
            return null;
        });
    }

    /** Guest projections hold DATA-only scalar metadata, never authority. */
    private static Map<String, Object> guestReceipt(Admission receipt) {
        return Map.of(
                "edge_index", (long) receipt.edgeIndex(),
                "target", receipt.target(),
                "flow_id", receipt.flowId(),
                "route_id", receipt.routeId(),
                "admitted", receipt.admitted(),
                "status", receipt.admitted() ? "admitted" : "rejected");
    }

    private record FanoutReports(
            List<Admission> host, List<Map<String, Object>> guest) { }

    /** Independent nontransactional branch admissions, with immutable
     * typed guest receipts preallocated BEFORE any irreversible mailbox send. */
    List<Admission> forwardAll(M value) {
        return deliverSelected(value, null).host();
    }

    List<Map<String, Object>> forwardAllGuest(M value) {
        return deliverSelected(value, null).guest();
    }

    /** Explicit selective fanout intersects the requested *names* with the
     * same immutable graph and, when configured, the current ActorGroup
     * membership. Return one receipt for each selected graph edge. */
    List<Admission> forwardSelected(Set<String> targets, M value) {
        return deliverSelected(value, Set.copyOf(Objects.requireNonNull(targets))).host();
    }

    private FanoutReports deliverSelected(M value, Set<String> requested) {
        return inLiveGeneration(() -> {
        var frame = current();
        Objects.requireNonNull(value, "pipeline payload");
        // Allocate independent receipt slots and resolve the immutable edge
        // order BEFORE reserving any route frame. A failed host allocation
        // must never strand a live, undeliverable correlation child.
        var out = selectedGroupEdges(frame.receiver(), requested);
        var result = new ArrayList<Admission>(out.size());
        var guestResult = new ArrayList<Map<String, Object>>(out.size());
        // No new guest wrappers or public reports may allocate after admission.
        var completed = Collections.unmodifiableList(result);
        var guestCompleted = Collections.unmodifiableList(guestResult);
        var reports = new FanoutReports(completed, guestCompleted);
        var children = session.forwardSelected(frame, out);
        // Pre-materialize EVERY successful AND failed branch receipt before
        // the first mailbox send. Allocation pressure must not turn a
        // nontransactional branch rejection into loss of earlier receipts.
        List<Admission> prepared;
        List<Admission> rejected;
        List<Map<String, Object>> guestPrepared;
        List<Map<String, Object>> guestRejected;
        try {
            var all = new ArrayList<Admission>(children.size());
            var allRejected = new ArrayList<Admission>(children.size());
            var allGuest = new ArrayList<Map<String, Object>>(children.size());
            var allGuestRejected = new ArrayList<Map<String, Object>>(children.size());
            for (int i = 0; i < children.size(); i++) {
                var child = children.get(i);
                int edgeIndex = edges.get(out.get(i));
                var accepted = new Admission(edgeIndex, child.receiver(),
                        child.flowId(), child.routeId(), true, null);
                all.add(accepted);
                allGuest.add(guestReceipt(accepted));
                // Even failure receipts must be allocated BEFORE the first
                // irreversible mailbox admission. The original rejection
                // becomes this preallocated exception's cause, without
                // creating a fresh receipt after an earlier send succeeded.
                var rejectedReceipt = new Admission(edgeIndex, child.receiver(),
                        child.flowId(), child.routeId(), false,
                        new IllegalStateException(
                                "pipeline mailbox admission rejected for " + child.receiver()));
                allRejected.add(rejectedReceipt);
                allGuestRejected.add(guestReceipt(rejectedReceipt));
            }
            prepared = all;
            rejected = allRejected;
            guestPrepared = allGuest;
            guestRejected = allGuestRejected;
        } catch (RuntimeException | Error preflight) {
            for (var unpublished : children)
                ActorPipelineRouteSession.retireDelivered(unpublished);
            throw preflight;
        }
        int next = 0;
        int definitelyAdmitted = 0;
        boolean currentSendUncertain = false;
        try {
            for (; next < children.size(); next++) {
                var child = children.get(next);
                try {
                    // A fatal failure inside host transport can occur AFTER
                    // enqueue, so treat the current child as possibly live
                    // until a scheduler-owned cleanup resolves its receipt.
                    currentSendUncertain = true;
                    owner.sendWithPipelineFrame(targets.get(child.receiver()), value, child, this);
                    currentSendUncertain = false;
                    definitelyAdmitted++;
                    // All receipt wrappers were materialized before enqueue.
                    result.add(prepared.get(next));
                    guestResult.add(guestPrepared.get(next));
                } catch (RuntimeException failure) {
                    if (ActorPipelineRouteSession.wasMailboxPublished(child)) {
                        // A post-enqueue error is never a rejected branch.
                        // Preserve its sealed frame for the recipient; do
                        // not falsely report failure and invite duplicate
                        // retries under a different route identifier.
                        ActorPipelineRouteSession.retireDelivered(frame);
                        throw new IllegalStateException(
                                "fanout DATA already published before runtime failure",
                                failure);
                    }
                    ActorPipelineRouteSession.retireDelivered(child);
                    var denied = rejected.get(next);
                    denied.failure().initCause(failure);
                    result.add(denied);
                    guestResult.add(guestRejected.get(next));
                }
            }
            // A completed fan-out attempt consumes the authenticated source
            // frame, even if individual mailbox branches were rejected.
            ActorPipelineRouteSession.retireDelivered(frame);
            return reports;
        } catch (RuntimeException | Error failure) {
            // Previously published branches retain their independent frames.
            // The current and later frames have not been published if the
            // error happened during receipt construction. A fatal error
            // during send is treated as terminal runtime failure; session
            // cleanup is idempotent and never claims a delivery succeeded.
            for (int rest = next; rest < children.size(); rest++) {
                var child = children.get(rest);
                if (!ActorPipelineRouteSession.wasMailboxPublished(child))
                    ActorPipelineRouteSession.retireDelivered(child);
            }
            throw failure;
        }
        });
    }

    private void sendChild(
            ActorPipelineRouteSession.MailFrame source,
            ActorPipelineRouteSession.MailFrame child, M value) {
        try {
            owner.sendWithPipelineFrame(targets.get(child.receiver()),
                    Objects.requireNonNull(value, "pipeline payload"), child, this);
        } catch (RuntimeException failed) {
            if (ActorPipelineRouteSession.wasMailboxPublished(child)) {
                // Accepted DATA is not a failed admission. Its envelope owns
                // child cleanup; do not let a caught exception replay source.
                ActorPipelineRouteSession.retireDelivered(source);
                throw new IllegalStateException(
                        "pipeline DATA already published; retry is unsafe", failed);
            }
            ActorPipelineRouteSession.retireDelivered(child);
            throw failed;
        } catch (Error fatal) {
            // Preserve fatal VM failure classification instead of wrapping
            // it as recoverable. Keep any published child in its mailbox.
            if (ActorPipelineRouteSession.wasMailboxPublished(child))
                ActorPipelineRouteSession.retireDelivered(source);
            else
                ActorPipelineRouteSession.retireDelivered(child);
            throw fatal;
        }
    }

    /** An actual mailbox rejection never consumes the source reply right.
     * A published message is never retried automatically. In particular,
     * ActorRuntime handles post-publication scheduler rejection as an
     * admitted envelope (with eventual STOP cleanup), so that exception
     * cannot be mistaken for a failed admission here. */
    private void sendReturnChild(
            ActorPipelineRouteSession.MailFrame source,
            ActorPipelineRouteSession.MailFrame child, M value) {
        try {
            owner.sendWithPipelineFrame(
                    targets.get(child.receiver()), value, child, this);
            // The source remains live until its replacement is accepted.
            ActorPipelineRouteSession.retireDelivered(source);
        } catch (RuntimeException rejected) {
            if (ActorPipelineRouteSession.wasMailboxPublished(child)) {
                ActorPipelineRouteSession.retireDelivered(source);
                throw new IllegalStateException(
                        "pipeline return DATA already published; retry is unsafe", rejected);
            }
            session.restoreRejectedReturn(source, child);
            throw rejected;
        } catch (Error fatal) {
            // A published child is owned by its envelope, not this catch.
            if (ActorPipelineRouteSession.wasMailboxPublished(child))
                ActorPipelineRouteSession.retireDelivered(source);
            else
                ActorPipelineRouteSession.retireDelivered(child);
            throw fatal;
        }
    }

    @Override
    public boolean authenticates(ActorPipelineRouteSession.MailFrame frame) {
        return session.ownsLive(frame);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void routeForward(Object value) {
        forward((M) value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void routeForwardRoundRobin(Object value) {
        forwardRoundRobin((M) value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void routeForwardTo(String target, Object value) {
        forwardTo(target, (M) value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void routeForwardByKey(String key, Object value) {
        forwardByKey(key, (M) value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> routeForwardAll(Object value) {
        return forwardAllGuest((M) value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void routeBackward(Object value) {
        backward((M) value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void routeReply(Object value) {
        reply((M) value);
    }

    /** Supervisor shutdown fences new selections. Pending admitted DATA may
     * still reach recipients; the compiler bridge can use this router only
     * through the matching scheduler-owned envelope authority. */
    void close() {
        owner.requirePipelineRegistrationHostAuthority();
        var write = publicationGate.writeLock();
        write.lock();
        try {
            session.close();
        } finally {
            write.unlock();
        }
    }
}
