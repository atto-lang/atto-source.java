public final class TerminalDrainReferenceTest {
    private static final int[][] NEXT = {
        {1,-1,-1,-1,-1,-1}, {-1,2,5,-1,-1,-1}, {-1,-1,-1,3,-1,-1},
        {-1,-1,-1,-1,4,5}, {-1,-1,-1,-1,-1,-1}, {-1,-1,-1,-1,-1,-1}
    };
    private static final int[][] PREFIX = {{},{0},{0,1},{0,1,3},{0,1,3,4},{0,2}};
    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("terminal-drain relation mismatch");
    }
    private static void check(int state, int event, int expected) {
        var gate = new TerminalDrainReference();
        for (int prior : PREFIX[state]) require(gate.apply(prior));
        require(gate.phase() == state);
        require(gate.apply(event) == (expected >= 0));
        int target = expected < 0 ? state : expected;
        require(gate.phase() == target);
        require(gate.refundable() == (target == 4));
    }
    public static void main(String[] args) {
        int pairs=0, accepted=0, wide=0;
        for (int state=0; state<6; state++) {
            for (int event=0; event<256; event++) {
                int expected=event<6 ? NEXT[state][event] : -1;
                check(state,event,expected);
                pairs++;
                if (expected>=0) accepted++;
            }
            for (int event : new int[]{Integer.MIN_VALUE,-65536,-1,256,65535,65536,Integer.MAX_VALUE}) {
                check(state,event,-1);
                wide++;
            }
        }
        require(pairs==1536 && accepted==6 && wide==42);
        System.out.println("PASS Java reference pairs=1536 accepted=6 wide=42");
    }
}
