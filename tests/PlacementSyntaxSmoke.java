package dev.oreslang.parser;

import java.util.List;

public final class PlacementSyntaxSmoke {
    private static final String[] KEYS = {"affinity", "telemetry", "max_parallelism", "unknown"};
    private static int cases;
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void visit(PlacementSyntax.Target target, int[] sequence, int depth) {
        var builder = new PlacementSyntax.Builder<Integer>(target);
        boolean expected = true;
        int mask = 0;
        for (int i = 0; i < depth; i++) {
            int k = sequence[i];
            if (k == 3 || (k == 2 && target == PlacementSyntax.Target.TASK) || (mask & (1 << k)) != 0) expected = false;
            mask |= 1 << k;
        }
        PlacementSyntax<Integer> result = null;
        try {
            for (int i = 0; i < depth; i++) builder.add(builder.field(KEYS[sequence[i]]), i);
            result = builder.finish();
        } catch (IllegalArgumentException e) { check(e.getMessage().startsWith("E_PLACEMENT_")); }
        check((result != null) == expected);
        if (result != null) {
            check(result.empty() == (depth == 0));
            check(result.policy() == null && result.fields().size() == depth);
            for (int i = 0; i < depth; i++) {
                check(result.fields().get(i).expression() == i);
                check(result.fields().get(i).field().ordinal() == sequence[i]);
            }
        }
        cases++;
        if (depth < sequence.length) for (int k = 0; k < KEYS.length; k++) {
            sequence[depth] = k; visit(target, sequence, depth + 1);
        }
    }
    public static void main(String[] args) {
        for (var target : PlacementSyntax.Target.values()) visit(target, new int[6], 0);
        var named = PlacementSyntax.named("policy");
        check(!named.empty() && named.fields().equals(List.of()) && named.policy().equals("policy"));
        var b = new PlacementSyntax.Builder<String>(PlacementSyntax.Target.ACTOR);
        var empty = b.finish();
        b.add(b.field("telemetry"), "true");
        check(empty.empty() && b.finish().fields().size() == 1);
        System.out.println("field_sequences=" + cases + " named_and_immutability=2");
    }
}
