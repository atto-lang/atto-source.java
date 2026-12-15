/** Standalone host protocol reference; not wired into ActorRuntime. */
public final class TerminalDrainReference {
    private int phase;
    public int phase() { return phase; }
    public boolean refundable() { return phase == 4; }
    public boolean apply(int event) {
        int target = switch (phase) {
            case 0 -> event == 0 ? 1 : -1;
            case 1 -> event == 1 ? 2 : event == 2 ? 5 : -1;
            case 2 -> event == 3 ? 3 : -1;
            case 3 -> event == 4 ? 4 : event == 5 ? 5 : -1;
            default -> -1;
        };
        if (target < 0) return false;
        phase = target;
        return true;
    }
}
