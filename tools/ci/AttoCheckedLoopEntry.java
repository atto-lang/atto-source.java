/** Runtime oracle deliberately uses ordinary widened stepwise loops, not the compiler plan. */
public final class AttoCheckedLoopEntry {
    private static int expected(int x) {
        long a=0,b=0;
        for(long i=0;i<128;i+=2) if(i<x) a+=i;
        for(long i=63;i>-1;i-=2) {
            b+=i;
            if(i==x) break;
        }
        return Math.toIntExact(a+b);
    }
    private static void check(int x) {
        int actual=RtPrimitiveModule.main(x), want=expected(x);
        if(actual!=want) throw new AssertionError("input="+x+" expected="+want+" actual="+actual);
    }
    public static void main(String[] args) {
        int rotation=Integer.parseInt(args[0]);
        if(rotation<0||rotation>=65536) throw new IllegalArgumentException("rotation");
        for(int k=0;k<65536;k++) check((short)((k+rotation)&65535));
        int[] edges={Integer.MIN_VALUE,Integer.MIN_VALUE+1,-65536,-32769,32768,65536,
            Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        for(int x:edges) check(x);
        System.out.println("CHECKED_LOOP_NATIVE_PASS vectors="+(65536+edges.length)+" rotation="+rotation);
    }
}
