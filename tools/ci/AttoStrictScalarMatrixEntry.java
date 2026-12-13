/** Native runtime test entry; loops and oracle are host Java, not guest lowering. */
public final class AttoStrictScalarMatrixEntry {
    private static void check(int a,int b,boolean reverse,boolean compute) {
        int expected;
        if (compute) expected = Math.toIntExact((long)a*b+a-b);
        else expected = Integer.compare(reverse?b:a,reverse?a:b)+2;
        int actual = RtPrimitiveModule.evaluate(a,b,reverse,compute);
        if (actual!=expected)
            throw new AssertionError("matrix mismatch: "+a+","+b+","+reverse+","+compute+
                    " expected="+expected+" actual="+actual);
    }
    public static void main(String[] args) {
        if (args.length!=1) throw new IllegalArgumentException("expected rotation");
        int rotation=Integer.parseInt(args[0]);
        if (rotation<0||rotation>255) throw new IllegalArgumentException("rotation");
        int arithmetic=0, comparison=0;
        for(int i=0;i<256;i++) for(int j=0;j<256;j++) {
            int a=(byte)((i+rotation)&255), b=(byte)((j+rotation)&255);
            for(boolean reverse:new boolean[]{false,true}) {
                check(a,b,reverse,true); arithmetic++;
                check(a,b,reverse,false); comparison++;
            }
        }
        int[] edges={Integer.MIN_VALUE,Integer.MIN_VALUE+1,-65536,-1,0,1,65536,
                Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        for(int a:edges) for(int b:edges) for(boolean reverse:new boolean[]{false,true}) {
            check(a,b,reverse,false); comparison++;
        }
        if(arithmetic!=131072||comparison!=131234) throw new AssertionError("coverage mismatch");
        System.out.println("STRICT_SCALAR_MATRIX_NATIVE_PASS arithmetic="+arithmetic+
                " comparison="+comparison+" rotation="+rotation);
    }
}
