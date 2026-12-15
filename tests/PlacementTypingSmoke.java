package dev.oreslang.parser;

public final class PlacementTypingSmoke {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int cases = 0;
        for (var target : PlacementSyntax.Target.values()) {
            for (var kind : PlacementTyping.Kind.values()) {
                var named = PlacementSyntax.named(kind);
                boolean expected = kind == (target == PlacementSyntax.Target.TASK
                        ? PlacementTyping.Kind.TASK_POLICY : PlacementTyping.Kind.ACTOR_POLICY);
                boolean accepted = false;
                try { var typed = PlacementTyping.check(target, named, k -> k);
                    check(typed.syntax() == named && typed.target() == target); accepted = true;
                } catch (IllegalArgumentException e) { check(e.getMessage().startsWith("E_PLACEMENT_TYPE")); }
                check(accepted == expected); cases++;
            }
            for (var field : PlacementSyntax.Field.values()) {
                for (var kind : PlacementTyping.Kind.values()) {
                    // Build an actor sidecar to test rechecking cross-target reuse.
                    var b = new PlacementSyntax.Builder<PlacementTyping.Kind>(PlacementSyntax.Target.ACTOR);
                    b.add(field, kind);
                    boolean expected = switch (field) {
                        case AFFINITY -> kind == PlacementTyping.Kind.AFFINITY;
                        case TELEMETRY -> kind == PlacementTyping.Kind.BOOL;
                        case MAX_PARALLELISM -> target == PlacementSyntax.Target.ACTOR
                                && kind == PlacementTyping.Kind.PARALLELISM;
                    };
                    boolean accepted = false;
                    try { PlacementTyping.check(target, b.finish(), k -> k); accepted = true; }
                    catch (IllegalArgumentException e) { check(e.getMessage().startsWith("E_PLACEMENT_")); }
                    check(accepted == expected); cases++;
                }
            }
        }
        var b = new PlacementSyntax.Builder<PlacementTyping.Kind>(PlacementSyntax.Target.ACTOR);
        b.add(PlacementSyntax.Field.TELEMETRY, PlacementTyping.Kind.BOOL);
        b.add(PlacementSyntax.Field.AFFINITY, PlacementTyping.Kind.AFFINITY);
        var visited = new java.util.ArrayList<PlacementTyping.Kind>();
        PlacementTyping.check(PlacementSyntax.Target.ACTOR, b.finish(), k -> { visited.add(k); return k; });
        check(visited.equals(java.util.List.of(PlacementTyping.Kind.BOOL, PlacementTyping.Kind.AFFINITY)));
        try { PlacementTyping.check(PlacementSyntax.Target.TASK, PlacementSyntax.named("policy"), k -> null);
            throw new AssertionError("null type accepted");
        } catch (IllegalArgumentException expected) { check(expected.getMessage().startsWith("E_PLACEMENT_TYPE")); }
        System.out.println("nominal_type_cases=" + cases + " additional_controls=2");
    }
}
