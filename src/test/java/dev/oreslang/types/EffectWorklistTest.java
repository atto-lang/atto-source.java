package dev.oreslang.types;

import dev.oreslang.types.EffectContracts.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class EffectWorklistTest {
    @Test void compareAgainstSynchronousRounds() {
        Random random = new Random(3906);
        for (int trial = 0; trial < 512; trial++) {
            Graph graph = new Graph();
            List<EffectContracts.Callable> defs = new ArrayList<>();
            int count = 1 + random.nextInt(16);
            for (int i = 0; i < count; i++) {
                List<Call> edges = new ArrayList<>();
                int degree = random.nextInt(6);
                for (int j = 0; j < degree; j++) {
                    edges.add(random.nextInt(8) == 0 ? Call.callback("mapper")
                        : Call.direct("f" + random.nextInt(count + 1)));
                }
                var effects = EnumSet.noneOf(Effect.class);
                if (random.nextBoolean()) effects.add(Effect.THROW);
                if (random.nextBoolean()) effects.add(Effect.values()[random.nextInt(Effect.values().length)]);
                var def = new EffectContracts.Callable("f" + i, effects, edges, null, random.nextBoolean());
                defs.add(def);
                graph.add(def);
            }
            // One extra round accounts for a missing target at the end of a simple path.
            Map<String, Set<Effect>> rows = new HashMap<>();
            for (var d : defs) rows.put(d.symbol(), d.direct());
            for (int round = 0; round <= count; round++) {
                Map<String, Set<Effect>> next = new HashMap<>();
                for (var d : defs) {
                    var row = new HashSet<>(d.direct());
                    for (var edge : d.calls()) {
                        if (edge.callbackParameter() || !rows.containsKey(edge.target())) {
                            row.add(Effect.UNKNOWN_CALL);
                        } else {
                            var target = defs.get(Integer.parseInt(edge.target().substring(1)));
                            var outgoing = new HashSet<>(rows.get(edge.target()));
                            if (target.trapsThrow()) outgoing.remove(Effect.THROW);
                            row.addAll(outgoing);
                        }
                    }
                    next.put(d.symbol(), row);
                }
                rows = next;
            }
            assertEquals(rows, graph.infer(), "trial " + trial);
        }
    }

    @Test void recursionWithBoundCallbackRetainsUnknownReentry() {
        Graph graph = new Graph();
        graph.add(EffectContracts.Callable.inferred("apply", Set.of(), List.of(Call.callback("mapper"))));
        graph.add(EffectContracts.Callable.trapping("inner", Set.of(Effect.IO, Effect.THROW), List.of(Call.direct("apply"))));
        assertEquals(Set.of(Effect.UNKNOWN_CALL, Effect.IO),
            graph.inferInvocation("apply", Map.of("mapper", "inner")), "recursive specialization");
        assertEquals(Set.of(Effect.UNKNOWN_CALL), graph.infer().get("apply"), "unbound graph");
    }
}
