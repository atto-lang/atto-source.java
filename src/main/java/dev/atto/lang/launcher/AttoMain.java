package dev.atto.lang.launcher;

/**
 * Canonical AttoLang JVM launcher. The historical OresMain remains the
 * compatibility entry and sole owner of argument parsing and process status.
 */
public final class AttoMain {
    private AttoMain() { }

    public static void main(String[] args) {
        dev.oreslang.launcher.OresMain.main(args);
    }
}
