package dev.oreslang.runtime;

/** Tests the activation predicate used by the runtime DATA gate, not ActorRuntime. */
public final class SingleSlotPublicationSmoke {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int checks = 0;
        for (long episode = 1; episode <= 4096; episode++) {
            for (boolean success : new boolean[]{false, true}) {
                long old = episode, next = old + 1;
                var a = new ActorRestartActivation(episode, new long[]{old});
                check(!a.visible(0, next));
                check(a.stage(episode, 0, next));
                check(!a.visible(0, next));
                check(!a.commit(episode));
                check(!a.initialized(episode + 1, 0, next));
                check(!a.initialized(episode, 0, old));
                if (success) {
                    check(a.initialized(episode, 0, next));
                    check(!a.visible(0, next));
                    check(a.commit(episode));
                    check(a.visible(0, next));
                    check(!a.visible(0, old));
                    check(!a.abort(episode));
                } else {
                    check(a.abort(episode));
                    check(!a.visible(0, next));
                    check(!a.initialized(episode, 0, next));
                    check(!a.commit(episode));
                    check(a.retained() == 1);
                    check(a.phase() == ActorRestartActivation.Phase.ROLLING_BACK);
                }
                checks += 12;
            }
        }
        System.out.printf("PASS SINGLE_SLOT_PUBLICATION cases=8192 checks=%d%n", checks);
    }
}
