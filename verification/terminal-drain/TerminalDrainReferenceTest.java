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
    // Independent legal-prefix oracle shared with JS, Rust, Cranelift and LLVM.
    private static void checkHistories() {
        int[] domain = {0,1,2,3,4,5,255};
        int[][] words = {{0,1,3,4},{0,1,3,5},{0,2}};
        int histories=0, steps=0, terminal=0, refunds=0, count=1;
        for (int length=0; length<=7; length++, count*=7) {
            for (int n=0; n<count; n++) {
                var gate = new TerminalDrainReference();
                int[] accepted = new int[4];
                int used=0, code=n;
                for (int i=0; i<length; i++) {
                    int event=domain[code%7]; code/=7;
                    boolean admit=false;
                    for (int[] word : words) {
                        if (used>=word.length || word[used]!=event) continue;
                        boolean prefix=true;
                        for (int j=0; j<used; j++) prefix &= word[j]==accepted[j];
                        admit |= prefix;
                    }
                    require(gate.apply(event)==admit);
                    if (admit) accepted[used++]=event;
                    int phase = (used==2 && accepted[1]==2) || (used==4 && accepted[3]==5) ? 5 : used;
                    require(gate.phase()==phase && gate.refundable()==(phase==4));
                    steps++;
                }
                histories++;
                if (gate.phase()==4 || gate.phase()==5) terminal++;
                if (gate.refundable()) refunds++;
            }
        }
        require(histories==960800 && steps==6565468 && terminal==208149 && refunds==7422);
        System.out.printf("PASS bounded histories histories=%d steps=%d terminal=%d refunds=%d%n", histories, steps, terminal, refunds);
    }
    public static void main(String[] args) {
        checkHistories();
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
