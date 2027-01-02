package dev.oreslang.launcher;

/** Test entry for the same handler used by OresMain. */
public final class ListBuildCommandTest {
    public static void main(String[] args) throws Exception {
        if (ListBuildCommand.handles(new String[]{"build", "guest.ores", "out"})
                || ListBuildCommand.handles(new String[]{"run", "guest.atto", "out"})
                || !ListBuildCommand.handles(args)) throw new AssertionError("build dispatch");
        System.exit(ListBuildCommand.run(args));
    }
}
