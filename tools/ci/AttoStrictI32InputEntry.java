/** Native runtime classpath contains only this entry and the emitted guest.
 * The iteration and oracle are host Java, NOT guest-loop lowering evidence.
 */
public final class AttoStrictI32InputEntry {
    private static void check(int x) {
        long y = x < 0 ? -((long)x) - 1L : (long)x;
        int expected = y == 0 ? 7 : Math.toIntExact(y);
        int actual = RtPrimitiveModule.evaluate(x);
        if (actual != expected)
            throw new AssertionError("input="+x+" expected="+expected+" actual="+actual);
    }

    public static void main(String[] args) {
        if (args.length != 1) throw new IllegalArgumentException("expected rotation");
        int rotation = Integer.parseInt(args[0]);
        if (rotation < 0 || rotation > 65535) throw new IllegalArgumentException("rotation");
        int count = 0;
        for (int i=0; i<65536; i++) {
            check((short)((i+rotation)&65535));
            count++;
        }
        for (int x : new int[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1,Integer.MIN_VALUE+2,
                Integer.MAX_VALUE-2,Integer.MAX_VALUE-1,Integer.MAX_VALUE,-1,0,1}) {
            check(x);
            count++;
        }
        if (count != 65545) throw new AssertionError("coverage");
        System.out.println("STRICT_I32_INPUT_NATIVE_PASS vectors="+count+" rotation="+rotation);
    }
}
