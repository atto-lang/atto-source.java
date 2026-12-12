package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import static dev.oreslang.parser.SchemaHeaderResolver.*;

public final class SchemaHeaderResolverTest {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("check " + checks);
        checks++;
    }
    private static Declaration d(String n, String b, boolean sealed, List<String> i, List<String> c) {
        return new Declaration(new SchemaHeader(n, false, b, i, c), sealed);
    }
    private static Declaration d(String n, String b) { return d(n, b, false, List.of(), List.of()); }
    private static void rejects(List<Declaration> ds, List<NamedObligation> os) {
        try { resolve(ds, os); } catch (IllegalArgumentException expected) { check(true); return; }
        throw new AssertionError("invalid graph accepted");
    }
    public static void main(String[] args) {
        var os = List.of(new NamedObligation("I", Kind.INTERFACE), new NamedObligation("T", Kind.TRAIT),
                         new NamedObligation("C", Kind.CONTRACT), new NamedObligation("D", Kind.CONTRACT));
        var ds = List.of(d("A", null, false, List.of("I"), List.of("C")),
                         d("B", "A", false, List.of("T"), List.of("D")), d("Z", "B"));
        var z = resolve(ds, os).get("Z");
        check(z.ancestors().equals(List.of("B", "A")));
        check(z.interfaces().equals(List.of("I", "T")));
        check(z.contracts().equals(List.of("C", "D")));
        check(resolve(ds.reversed(), os.reversed()).equals(resolve(ds, os)));
        rejects(List.of(d("A", "Missing")), os);
        rejects(List.of(d("A", "I")), os);
        rejects(List.of(d("A", "A")), os);
        rejects(List.of(d("A", "B"), d("B", "A"), d("Unused", null)), os);
        rejects(List.of(d("A", null, true, List.of(), List.of()), d("B", "A")), os);
        rejects(List.of(d("A", null), d("A", null)), os);
        rejects(List.of(d("I", null)), os);
        rejects(List.of(d("A", null, false, List.of("C"), List.of())), os);
        rejects(List.of(d("A", null, false, List.of(), List.of("I"))), os);
        rejects(List.of(d("A", null, false, List.of("I", "I"), List.of())), os);
        rejects(List.of(d("A", null, false, List.of(), List.of("C", "C"))), os);
        rejects(List.of(d("A", null)), List.of(os.getFirst(), os.getFirst()));
        var tooMany = new ArrayList<Declaration>();
        for (int i = 0; i < 129; i++) tooMany.add(d("S" + i, null));
        rejects(tooMany, os);
        // Exhaustively enumerate parent functions over four labeled vertices or no parent.
        // Independent transitive-closure oracle detects cycles without DFS.
        int accepted = 0, rejected = 0;
        for (int code = 0; code < 625; code++) {
            int n = code;
            int[] parent = new int[4];
            boolean[][] reach = new boolean[4][4];
            var graph = new ArrayList<Declaration>();
            for (int i = 0; i < 4; i++) {
                parent[i] = n % 5 - 1; n /= 5;
                if (parent[i] >= 0) reach[i][parent[i]] = true;
                graph.add(d("S" + i, parent[i] < 0 ? null : "S" + parent[i]));
            }
            for (int k = 0; k < 4; k++) for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++)
                reach[i][j] |= reach[i][k] && reach[k][j];
            boolean cycle = false;
            for (int i = 0; i < 4; i++) cycle |= reach[i][i];
            if (cycle) { rejects(graph, List.of()); rejected++; continue; }
            Map<String, Resolved> result = resolve(graph, List.of());
            for (int i = 0; i < 4; i++) {
                var actual = result.get("S" + i).ancestors();
                var expected = new ArrayList<String>();
                for (int j = 0; j < 4; j++) if (reach[i][j]) expected.add("S" + j);
                var sorted = new ArrayList<>(actual); Collections.sort(sorted);
                check(sorted.equals(expected));
            }
            check(result.equals(resolve(graph.reversed(), List.of())));
            accepted++;
        }
        check(accepted == 125 && rejected == 500);
        System.out.println(checks + " checks; " + accepted + " acyclic / " + rejected + " cyclic graphs");
    }
}
