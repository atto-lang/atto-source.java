import dev.oreslang.types.EffectContracts;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Dependency-free JDK21 runner for the effect-closure bounded proof.
 *
 * Exhausts 512 directed three-function call graphs, 64 combinations of
 * direct IO/PANIC assignments, and all three starting roots (98,304 roots).
 * This verifies the analysis library, NOT compiler construction of call edges.
 */
public final class VerifyEffectClosure {
    private static final String[] SYMBOLS = { "f0", "f1", "f2" };

    private VerifyEffectClosure() { }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private static Set<EffectContracts.Effect> oracle(int edges, int effects, int root) {
        var reached = new boolean[3];
        var queue = new ArrayDeque<Integer>();
        reached[root] = true;
        queue.add(root);
        var result = EnumSet.noneOf(EffectContracts.Effect.class);
        while (!queue.isEmpty()) {
            int source = queue.removeFirst();
            if ((effects & (1 << source)) != 0) result.add(EffectContracts.Effect.IO);
            if ((effects & (1 << (source + 3))) != 0)
                result.add(EffectContracts.Effect.PANIC);
            for (int target = 0; target < 3; ++target) {
                if (!reached[target] && (edges & (1 << (3 * source + target))) != 0) {
                    reached[target] = true;
                    queue.addLast(target);
                }
            }
        }
        return result;
    }

    public static void main(String[] args) {
        require(args.length == 0, "no arguments accepted");
        int checked = 0;
        for (int edges = 0; edges < 512; edges++) {
            for (int effects = 0; effects < 64; effects++) {
                var graph = new EffectContracts.Graph();
                for (int source = 0; source < 3; source++) {
                    var direct = EnumSet.noneOf(EffectContracts.Effect.class);
                    if ((effects & (1 << source)) != 0) direct.add(EffectContracts.Effect.IO);
                    if ((effects & (1 << (source + 3))) != 0)
                        direct.add(EffectContracts.Effect.PANIC);
                    var calls = new ArrayList<EffectContracts.Call>();
                    for (int target = 0; target < 3; target++) {
                        if ((edges & (1 << (3 * source + target))) != 0)
                            calls.add(EffectContracts.Call.direct(SYMBOLS[target]));
                    }
                    graph.add(EffectContracts.Callable.inferred(SYMBOLS[source], direct, calls));
                }
                Map<String, Set<EffectContracts.Effect>> actual = graph.infer();
                for (int root = 0; root < 3; root++) {
                    Set<EffectContracts.Effect> expected = oracle(edges, effects, root);
                    require(expected.equals(actual.get(SYMBOLS[root])),
                        "bad transitive effects, graph=" + edges
                        + " direct=" + effects + " root=" + root);
                    ++checked;
                }
            }
        }
        var escaped = new EffectContracts.Graph();
        escaped.add(EffectContracts.Callable.trapping("trapped",
            Set.of(EffectContracts.Effect.THROW, EffectContracts.Effect.PANIC),
            List.of(EffectContracts.Call.direct("unresolved.ffi"))));
        escaped.add(EffectContracts.Callable.inferred("caller", Set.of(),
            List.of(EffectContracts.Call.direct("trapped"))));
        require(escaped.infer().get("caller").equals(Set.of(
            EffectContracts.Effect.PANIC, EffectContracts.Effect.UNKNOWN_CALL)),
            "trapping must not hide panic or missing FFI targets");
        // Exhaust all subsets of two uncertainty bits plus ordinary failure
        // effects. The expected admission predicate is independent of inference.
        var alphabet = new EffectContracts.Effect[] {
            EffectContracts.Effect.UNKNOWN_CALL, EffectContracts.Effect.FFI_UNKNOWN,
            EffectContracts.Effect.THROW, EffectContracts.Effect.RAISE,
            EffectContracts.Effect.PANIC, EffectContracts.Effect.CANCELLATION
        };
        int admissionChecks = 0;
        for (int mask = 0; mask < (1 << alphabet.length); mask++) {
            var allowance = EnumSet.noneOf(EffectContracts.Effect.class);
            for (int bit = 0; bit < alphabet.length; bit++) {
                if ((mask & (1 << bit)) != 0) allowance.add(alphabet[bit]);
            }
            for (int actualMask = 0; actualMask < (1 << alphabet.length); actualMask++) {
                var direct = EnumSet.noneOf(EffectContracts.Effect.class);
                for (int bit = 0; bit < alphabet.length; bit++) {
                    if ((actualMask & (1 << bit)) != 0) direct.add(alphabet[bit]);
                }
                boolean expected = (mask & 3) == 0 && (actualMask & ~mask) == 0;
                var admission = new EffectContracts.Graph();
                admission.add(new EffectContracts.Callable("entry", direct, List.of(), allowance));
                require(admission.infer().get("entry").equals(direct),
                        "open-world report lost effects");
                boolean wholeAccepted;
                try {
                    admission.validate();
                    wholeAccepted = true;
                } catch (IllegalArgumentException denied) {
                    wholeAccepted = false;
                }
                require(wholeAccepted == expected, "whole graph admitted invalid allowance");
                boolean invocationAccepted;
                try {
                    admission.validateInvocation("entry", Map.of());
                    invocationAccepted = true;
                } catch (IllegalArgumentException denied) {
                    invocationAccepted = false;
                }
                require(invocationAccepted == expected, "invocation admitted invalid allowance");
                admissionChecks += 2;
            }
        }
        // A callback label that collides with a known target is still unknown
        // unless explicitly specialized, and cannot be made safe by allowance.
        var callbacks = new EffectContracts.Graph();
        callbacks.add(EffectContracts.Callable.inferred("slot", Set.of(), List.of()));
        callbacks.add(new EffectContracts.Callable("entry", Set.of(),
                List.of(EffectContracts.Call.callback("slot")),
                Set.of(EffectContracts.Effect.UNKNOWN_CALL)));
        require(callbacks.infer().get("entry").equals(Set.of(EffectContracts.Effect.UNKNOWN_CALL)),
                "callback slot was resolved by label");
        for (Map<String, String> binding : List.of(Map.<String, String>of(), Map.of("slot", "slot"))) {
            boolean denied = false;
            try {
                callbacks.validateInvocation("entry", binding);
            } catch (IllegalArgumentException expected) {
                denied = expected.getMessage().contains("unverifiable effect allowance");
            }
            require(denied, "callback invocation accepted unverifiable allowance");
        }
        System.out.println("PASS " + admissionChecks + " bounded effect admission decisions");
        System.out.println("PASS " + checked
            + " effect-closure roots + trap/FFI negative control (bounded model only)");
    }
}
