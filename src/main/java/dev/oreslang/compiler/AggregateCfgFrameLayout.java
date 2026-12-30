package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;

import static dev.oreslang.compiler.AggregateCfgLifetimeAdmission.Storage;

/**
 * Composition boundary for a complete explicit lifetime CFG and fixed-size
 * frame candidates. No CFG node number is interpreted as a lifetime interval:
 * every allocated slot in a domain is conservatively live for the entire frame.
 * This is a logical layout, not source extraction, machine-stack allocation,
 * physical frame materialization, or an authority to access storage.
 */
final class AggregateCfgFrameLayout {
    private AggregateCfgFrameLayout() {}
    record Capture(int bytes, int alignment, boolean allowContinuation) {}
    record Slot(Storage storage, int offset, int bytes, int alignment) {}
    record Plan(List<Slot> slots, int stackBytes, int stackAlignment,
                int continuationBytes, int continuationAlignment, int reachableStates) {
        Plan { slots = List.copyOf(slots); }
    }

    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("E_AGGREGATE_CFG_FRAME_LAYOUT_V1: " + reason);
    }

    static Plan plan(List<Capture> input, List<Boolean> dynamic,
                     List<AggregateCfgLifetimeAdmission.Node> cfg, boolean complete,
                     int stackBudget, int continuationBudget) {
        if (input == null || dynamic == null
                || input.size() > AggregateCfgLifetimeAdmission.MAX_OWNERS
                || dynamic.size() > AggregateCfgLifetimeAdmission.MAX_OWNERS)
            throw deny("capture inventory");
        final List<Capture> captures;
        final List<Boolean> dynamicSnapshot;
        try {
            captures = List.copyOf(input);
            dynamicSnapshot = List.copyOf(dynamic);
        } catch (NullPointerException ex) {
            throw deny("null capture inventory entry");
        }
        if (captures.size() > AggregateCfgLifetimeAdmission.MAX_OWNERS
                || captures.size() != dynamicSnapshot.size())
            throw deny("capture inventory mismatch");
        for (Capture c : captures) {
            if (c.bytes() <= 0 || c.bytes() > AggregateStackLayout.MAX_BYTES
                    || c.alignment() <= 0 || c.alignment() > AggregateStackLayout.MAX_ALIGNMENT
                    || Integer.bitCount(c.alignment()) != 1)
                throw deny("invalid capture extent");
        }
        var verified = AggregateCfgLifetimeAdmission.verify(dynamicSnapshot, cfg, complete);
        var stack = new ArrayList<AggregateStackLayout.Lifetime>();
        var continuation = new ArrayList<AggregateStackLayout.Lifetime>();
        for (int i = 0; i < captures.size(); i++) {
            Capture c = captures.get(i);
            var lifetime = new AggregateStackLayout.Lifetime(0, 1, c.bytes(), c.alignment());
            switch (verified.storage().get(i)) {
                case UNUSED -> { }
                case STACK -> stack.add(lifetime);
                case CONTINUATION -> {
                    if (!c.allowContinuation()) throw deny("stack-only capture crosses suspension");
                    continuation.add(lifetime);
                }
                case ACTOR_HEAP -> throw deny("heap placement forbidden for frame capture");
            }
        }
        // No reuse across paths or loop iterations, even when disjointness
        // appears likely. The two domains have separate, explicit budgets.
        var s = AggregateStackLayout.plan(stack, stackBudget);
        var k = AggregateStackLayout.plan(continuation, continuationBudget);
        int si = 0, ki = 0;
        var slots = new ArrayList<Slot>();
        for (int i = 0; i < captures.size(); i++) {
            Capture c = captures.get(i);
            Storage storage = verified.storage().get(i);
            int offset = switch (storage) {
                case UNUSED -> -1;
                case STACK -> s.slots().get(si++).offset();
                case CONTINUATION -> k.slots().get(ki++).offset();
                case ACTOR_HEAP -> throw new AssertionError("unreachable heap placement");
            };
            slots.add(new Slot(storage, offset, storage == Storage.UNUSED ? 0 : c.bytes(),
                    storage == Storage.UNUSED ? 1 : c.alignment()));
        }
        return new Plan(slots, s.bytes(), s.alignment(), k.bytes(), k.alignment(),
                verified.reachableStates());
    }
}
