package dev.oreslang.launcher;

import java.util.*;

public class ImportCycleWitnessTest {
    public static void main(String[] args) {
        var deps = Map.of("a", Set.of("c", "out"), "b", Set.of("a"),
                "c", Set.of("b"), "out", Set.<String>of(), "x", Set.of("x"));
        var result = ImportCycleWarnings.forGraph(
                List.of(List.of("x"), List.of("out"), List.of("b","c","a")), deps::get);
        if (!result.equals(List.of("warning[W-CIRCULAR-IMPORT] a -> c -> b -> a",
                "warning[W-CIRCULAR-IMPORT] x -> x"))) throw new AssertionError(result);
    }
}
