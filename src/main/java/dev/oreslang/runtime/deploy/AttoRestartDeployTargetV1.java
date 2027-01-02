package dev.oreslang.runtime.deploy;

/**
 * A target whose actors can start on a promoted version. So it can be kept
 * across a restart ({@link AttoDeployEndpointV1#keepPromoted}).
 *
 * <p>{@link AttoDeployEndpointV1#add} waits for {@link #load}, so loading must
 * be able to finish without the thread that calls {@code add}.</p>
 */
public interface AttoRestartDeployTargetV1 extends AttoDeployTargetV1 {
    /**
     * Makes a loaded image the version that the first member starts on. Called once, before the polling thread
     * sees the target. If it is refused, the target must be as it was. This one only works while there are no members.
     */
    default Outcome begin(Object image) {
        State empty = state();
        if (empty.stableMembers() + empty.candidateMembers() != 0) return Outcome.refused(AttoDeployRouteV1.BUSY, "there are actors already");
        Outcome done = null;
        for (Change change : new Change[]{new Change.Stage(image), new Change.SetTraffic(AttoDeployRouteV1.BUCKETS), new Change.Promote()}) {
            done = run(change, state().epoch());
            if (done.status() == AttoDeployRouteV1.OK) continue;
            if (!(change instanceof Change.Stage)) {
                run(new Change.SetTraffic(0), state().epoch());
                run(new Change.Abort(), state().epoch());
            }
            break;
        }
        return done;
    }

    /** Whether what the actors save is still there for the next process. Then the endpoint also records a version before it runs
     * anything, until that version has left or is the recorded stable one. */
    default boolean stateOutlivesProcess() { return false; }

    /**
     * Takes in a loaded image that an earlier process was trying when it ended, only so that the stable
     * version can go on with what it saved. Called after {@link #begin}, before the polling thread sees the
     * target. The image gets no traffic, and {@link #retire} says when it is not needed any more.
     */
    default Outcome takeBack(Object image) { return Outcome.refused(AttoDeployRouteV1.INVALID_ARGUMENT, "its actors save nothing"); }
}
