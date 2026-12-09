package atto.interop.fixture;
public final class ForeignMath {
    private ForeignMath() {}
    public static long combine(long left, long right) {
        return Math.addExact(Math.multiplyExact(left, 3L), right);
    }
}
