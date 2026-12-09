package dev.oreslang.compiler;

/** Widened signed-i32 transfer endpoints; the caller must check representability. */
record CheckedI32ArithmeticBounds(long lo, long hi) {
    private static void input(long lo, long hi) {
        if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi)
            throw new IllegalArgumentException("invalid signed i32 input interval");
    }
    static CheckedI32ArithmeticBounds add(long al, long ah, long bl, long bh) {
        input(al,ah); input(bl,bh);
        return new CheckedI32ArithmeticBounds(al+bl,ah+bh);
    }
    static CheckedI32ArithmeticBounds subtract(long al, long ah, long bl, long bh) {
        input(al,ah); input(bl,bh);
        return new CheckedI32ArithmeticBounds(al-bh,ah-bl);
    }
    static CheckedI32ArithmeticBounds negate(long lo, long hi) {
        input(lo,hi);
        return new CheckedI32ArithmeticBounds(-hi,-lo);
    }
    static CheckedI32ArithmeticBounds multiply(long al, long ah, long bl, long bh) {
        input(al,ah); input(bl,bh);
        long p=al*bl,q=al*bh,r=ah*bl,s=ah*bh;
        return new CheckedI32ArithmeticBounds(Math.min(Math.min(p,q),Math.min(r,s)),
                Math.max(Math.max(p,q),Math.max(r,s)));
    }
    boolean fits() { return lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE; }
}
