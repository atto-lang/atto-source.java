/** Two independent host reducers; not a scheduler or physical reclamation test. */
public final class TerminalDrainProductTest {
    private static final int[][] PREFIX = {{},{0},{0,1},{0,1,3},{0,1,3,4},{0,2},{0,1,3,5}};
    private static final int[][] WORDS = {{0,1,3,4},{0,1,3,5},{0,2}};
    private static final int[] DOMAIN = {0,1,2,3,4,5,255};
    private static void require(boolean ok) { if (!ok) throw new AssertionError("product mismatch"); }
    private static int phase(int[] h, int n) {
        return (n==2 && h[1]==2) || (n==4 && h[3]==5) ? 5 : n;
    }
    // Encode final phases and ordered admission bits for comparison.
    private static int replay(int[] a, int[] b, int first, int second) {
        var gates = new TerminalDrainReference[]{new TerminalDrainReference(),new TerminalDrainReference()};
        int[][] histories = {new int[4],new int[4]};
        int[] used = {a.length,b.length};
        System.arraycopy(a,0,histories[0],0,a.length);
        System.arraycopy(b,0,histories[1],0,b.length);
        for (int lane=0;lane<2;lane++)
            for (int i=0;i<used[lane];i++) require(gates[lane].apply(histories[lane][i]));
        int mask=0;
        for (int eventId : new int[]{first,second}) {
            int lane=eventId/DOMAIN.length, event=DOMAIN[eventId%DOMAIN.length], other=1-lane;
            int before=gates[other].phase(); boolean refund=gates[other].refundable(), admit=false;
            for (int[] word : WORDS) {
                if (used[lane]>=word.length || word[used[lane]]!=event) continue;
                boolean prefix=true;
                for (int j=0;j<used[lane];j++) prefix &= word[j]==histories[lane][j];
                admit |= prefix;
            }
            require(gates[lane].apply(event)==admit);
            if (admit) histories[lane][used[lane]++]=event;
            mask=(mask<<1)|(admit?1:0);
            require(gates[other].phase()==before && gates[other].refundable()==refund);
            for(int i=0;i<2;i++) {
                int want=phase(histories[i],used[i]);
                require(gates[i].phase()==want && gates[i].refundable()==(want==4));
            }
        }
        return (gates[0].phase()<<5)|(gates[1].phase()<<2)|mask;
    }
    public static void main(String[] args) {
        int schedules=0,steps=0,commutations=0;
        for(int[] a:PREFIX) for(int[] b:PREFIX)
            for(int f=0;f<2*DOMAIN.length;f++) for(int s=0;s<2*DOMAIN.length;s++) {
                int result=replay(a,b,f,s); schedules++; steps+=2;
                if(f/DOMAIN.length!=s/DOMAIN.length) {
                    int reverse=replay(a,b,s,f); schedules++; steps+=2; commutations++;
                    require((result>>>2)==(reverse>>>2));
                    require((result&1)==((reverse>>>1)&1) && ((result>>>1)&1)==(reverse&1));
                }
            }
        require(schedules==14406 && steps==28812 && commutations==4802);
        System.out.printf("PASS PRODUCT schedules=%d steps=%d commutations=%d%n",schedules,steps,commutations);
    }
}
